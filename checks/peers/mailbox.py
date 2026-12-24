"""Two-client, loopback-only HTTPS mailbox for disposable Android tests."""
import contextlib
import hashlib
import hmac
import os
from pathlib import Path
import secrets
import sqlite3
import ssl
import sys
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

MAX_PACKET = 65536
MAX_ROWS = 256
MARKERS = (b"Offline ref ", b"Delivered ref ", b"Kal dekha korbi?", b"Haan, milte hain.")


def initialize(folder):
    folder.mkdir(mode=0o700, parents=True, exist_ok=True)
    for side in ("A", "B"):
        with (folder / side).open("x") as f:
            f.write(secrets.token_hex(32))


class Inbox:
    def __init__(self, folder):
        self.path = folder / "queue.sqlite"
        self.credentials = {side: "Bearer " + (folder / side).read_text() for side in ("A", "B")}
        self.send_only = {side: "Bearer " + hmac.new(token[7:].encode("ascii"),
            b"Lantahur/send/v3", hashlib.sha256).hexdigest() for side, token in self.credentials.items()}
        with contextlib.closing(sqlite3.connect(self.path)) as db:
            db.execute("CREATE TABLE IF NOT EXISTS cards(side TEXT PRIMARY KEY, public BLOB NOT NULL)")
            db.execute("""CREATE TABLE IF NOT EXISTS packets(
                seq INTEGER PRIMARY KEY, recipient TEXT NOT NULL, digest BLOB NOT NULL,
                body BLOB, UNIQUE(recipient,digest))""")

    def transact(self, side, path, body):
        with contextlib.closing(sqlite3.connect(self.path)) as db, db:
            db.execute("BEGIN IMMEDIATE")
            if path == "/pair":
                # Each bearer is assigned one role. Never replace a registered key.
                if not ((side == "A" and len(body)==33) or
                        (side == "B" and 1500 <= len(body) <= 4096)):
                    return 400, b""
                db.execute("INSERT OR IGNORE INTO cards VALUES(?,?)", (side,body))
                if db.execute("SELECT public FROM cards WHERE side=?", (side,)).fetchone()[0] != body:
                    return 409, b""
                peer = db.execute("SELECT public FROM cards WHERE side<>?", (side,)).fetchone()
                return (200, peer[0]) if peer else (204, b"")
            if path == "/send":
                if not 2 <= len(body) <= MAX_PACKET or any(m in body for m in MARKERS):
                    return 400, b""
                target = "B" if side == "A" else "A"
                digest = hashlib.sha256(body).digest()
                if db.execute("SELECT 1 FROM packets WHERE recipient=? AND digest=?", (target, digest)).fetchone():
                    return 200, digest
                if db.execute("SELECT count(*) FROM packets WHERE recipient=?", (target,)).fetchone()[0] >= MAX_ROWS:
                    return 429, b""
                db.execute("INSERT INTO packets(recipient,digest,body) VALUES(?,?,?)", (target, digest, body))
                return 201, digest
            if path == "/next" and not body:
                row = db.execute("SELECT body FROM packets WHERE recipient=? AND body IS NOT NULL ORDER BY seq LIMIT 1",
                                 (side,)).fetchone()
                return (200, row[0]) if row else (204, b"")
            if path == "/ack" and len(body) == 32:
                # Preserve a bounded receipt so a late send retry cannot requeue an acknowledged frame.
                count = db.execute("UPDATE packets SET body=NULL WHERE recipient=? AND digest=?", (side, body)).rowcount
                return (204 if count else 404), b""
            return 400, b""


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def setup(self):
        self.request.settimeout(8)
        super().setup()

    def do_POST(self):
        supplied = self.headers.get_all("Authorization", [])
        if len(supplied) != 1 or not supplied[0].isascii():
            return self.answer(401)
        side = next((s for s, token in self.server.store.credentials.items()
                     if hmac.compare_digest(token, supplied[0])), None)
        if not side and self.path == "/send":
            side = next((s for s, token in self.server.store.send_only.items()
                         if hmac.compare_digest(token, supplied[0])), None)
        if not side:
            return self.answer(401)
        lengths = self.headers.get_all("Content-Length", [])
        if ("Transfer-Encoding" in self.headers or len(lengths) != 1 or not lengths[0].isascii()
                or not lengths[0].isdigit() or len(lengths[0]) > 6):
            return self.answer(400)
        size = int(lengths[0])
        if size > MAX_PACKET:
            return self.answer(413)
        body = self.rfile.read(size)
        if len(body) != size:
            return self.answer(400)
        self.answer(*self.server.store.transact(side, self.path, body))

    def answer(self, code, body=b""):
        self.send_response(code)
        self.send_header("Cache-Control", "no-store")
        if code != 204:
            self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        if body:
            self.wfile.write(body)


def serve(folder, port):
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.minimum_version = ssl.TLSVersion.TLSv1_2
    context.load_cert_chain(folder / "cert.pem", folder / "key.pem")
    with ThreadingHTTPServer(("127.0.0.1", port), Handler) as server:
        server.store = Inbox(folder)
        server.socket = context.wrap_socket(server.socket, server_side=True)
        (folder / "ready").write_text(str(server.server_port))
        server.serve_forever()


if __name__ == "__main__":
    os.umask(0o077)
    folder = Path(sys.argv[2])
    if sys.argv[1] == "init":
        initialize(folder)
    elif sys.argv[1] == "serve":
        serve(folder, int(sys.argv[3]))
    elif sys.argv[1] == "verify":
        with contextlib.closing(sqlite3.connect(folder / "queue.sqlite")) as db:
            rows = db.execute("SELECT recipient,length(digest),body IS NULL FROM packets ORDER BY seq").fetchall()
            if rows != [("B",32,1), ("A",32,1)]:
                raise RuntimeError("Unexpected final receipt counts")
            print("PASS two unique HTTPS deliveries, two receipts and zero pending packets")
    else:
        raise ValueError("Unknown action")
