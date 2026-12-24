"""Persistent per-pair store for the Lantahur Pilot wire format."""
from contextlib import contextmanager
import hashlib
import hmac
import os
from pathlib import Path
import re
import secrets
import sqlite3
import time

SCHEMA = 1
MAX_PAIRS = 100
MAX_FRAMES = 256  # per destination for the lifetime of a pilot pair
MAX_PACKET = 65536
MAX_PENDING_BYTES = 2 * 1024 * 1024
MAX_TOTAL_BYTES = 128 * 1024 * 1024
SCHEMA_SQL = """
BEGIN IMMEDIATE;
CREATE TABLE config (origin TEXT NOT NULL);
CREATE TABLE pairs (
    pid TEXT PRIMARY KEY,
    deadline INTEGER NOT NULL,
    active INTEGER NOT NULL DEFAULT 0 CHECK(active IN (0,1))
);
CREATE INDEX pending_pairs ON pairs(deadline) WHERE active=0;
CREATE TABLE identities (
    pid TEXT NOT NULL REFERENCES pairs(pid) ON DELETE CASCADE,
    side TEXT NOT NULL CHECK(side IN ('A','B')),
    verifier BLOB NOT NULL UNIQUE CHECK(length(verifier)=32),
    card BLOB,
    PRIMARY KEY(pid,side)
);
CREATE TABLE frames (
    seq INTEGER PRIMARY KEY,
    pid TEXT NOT NULL,
    dest TEXT NOT NULL,
    digest BLOB NOT NULL CHECK(length(digest)=32),
    body BLOB CHECK(body IS NULL OR length(body) BETWEEN 2 AND 65536),
    UNIQUE(pid,dest,digest),
    FOREIGN KEY(pid,dest) REFERENCES identities(pid,side) ON DELETE CASCADE
);
CREATE INDEX fifo ON frames(pid,dest,seq) WHERE body IS NOT NULL;
CREATE TABLE capacity (singleton INTEGER PRIMARY KEY CHECK(singleton=1), used INTEGER NOT NULL CHECK(used>=0));
INSERT INTO capacity VALUES(1,0);
CREATE TRIGGER received AFTER INSERT ON frames BEGIN
    UPDATE capacity SET used=used+length(NEW.body);
END;
CREATE TRIGGER acknowledged AFTER UPDATE OF body ON frames WHEN OLD.body IS NOT NULL AND NEW.body IS NULL BEGIN
    UPDATE capacity SET used=used-length(OLD.body);
END;
CREATE TRIGGER removed AFTER DELETE ON frames WHEN OLD.body IS NOT NULL BEGIN
    UPDATE capacity SET used=used-length(OLD.body);
END;
"""

def digest(data):
    return hashlib.sha256(data).digest()


def canonical_origin(value):
    # Mirror the installed client's origin grammar and disallow malformed DNS labels.
    if not re.fullmatch(r"https://[a-z0-9][a-z0-9.-]{1,249}[.][a-z]{2,24}", value):
        raise ValueError("Use an HTTPS DNS origin without a path, credentials or port")
    host = value[8:]
    if len(host) > 253 or not all(re.fullmatch("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?", label)
                                  for label in host.split(".")):
        raise ValueError("Malformed DNS label")
    return value


def check_dir(directory):
    if directory.is_symlink() or directory.stat().st_uid != os.getuid() or directory.stat().st_mode & 0o077:
        raise ValueError("Use a private state directory owned by this account (0700)")


def database(directory):
    check_dir(directory)
    path = directory / "relay.sqlite3"
    if path.is_symlink() or not path.is_file() or path.stat().st_mode & 0o077:
        raise ValueError("Missing or unsafe database. Initialize a new private state directory explicitly.")
    db = sqlite3.connect(path.absolute().as_uri() + "?mode=rw", uri=True, timeout=3, isolation_level=None)
    db.execute("PRAGMA foreign_keys=ON")
    db.execute("PRAGMA synchronous=FULL")
    db.execute("PRAGMA secure_delete=ON")
    return db


def initialize(directory, origin):
    canonical_origin(origin)
    directory.mkdir(mode=0o700, parents=True, exist_ok=True)
    check_dir(directory)
    path = directory / "relay.sqlite3"
    os.close(os.open(path, os.O_CREAT | os.O_WRONLY | os.O_EXCL, 0o600))
    db = database(directory)
    try:
        if db.execute("PRAGMA journal_mode=WAL").fetchone()[0] != "wal":
            raise RuntimeError("WAL unavailable")
        db.executescript(SCHEMA_SQL)
        db.execute("INSERT INTO config VALUES(?)", (origin,))
        db.execute(f"PRAGMA user_version={SCHEMA}")
        db.commit()
    finally:
        db.close()


def valid_card(side, data):
    if side == "A":
        return len(data) == 33 and data[0] == 5
    # PeerSession.publishOnce() starts with a version, registration ID and
    # six big-endian, length-prefixed fields. Only the client verifies signatures.
    if not 1500 <= len(data) <= 4096 or data[0] != 1 or not 1 <= int.from_bytes(data[1:5],"big") <= 16383:
        return False
    pos = 5
    for size in (33, 33, 33, 64, None, 64):
        if pos+2 > len(data):
            return False
        n = int.from_bytes(data[pos:pos+2],"big")
        pos += 2
        if pos+n > len(data) or not 1 <= n <= 2048 or (size is not None and n != size):
            return False
        if size == 33 and data[pos] != 5:
            return False
        pos += n
    return pos == len(data)


class Store:
    """Use on one thread. Separate operator processes synchronize via SQLite."""
    def __init__(self, directory, clock=time.time):
        self.db = database(Path(directory))
        self.clock = clock
        try:
            if self.db.execute("PRAGMA user_version").fetchone()[0] != SCHEMA:
                raise ValueError("Database schema mismatch")
            # Existing pairs keep their original capabilities. New invitations
            # also receive an independently checked, send-only verifier.
            self.db.execute("""CREATE TABLE IF NOT EXISTS send_permissions (
                verifier BLOB PRIMARY KEY CHECK(length(verifier)=32),
                pid TEXT NOT NULL, side TEXT NOT NULL, UNIQUE(pid,side),
                FOREIGN KEY(pid,side) REFERENCES identities(pid,side) ON DELETE CASCADE)""")
            self.origin = canonical_origin(self.db.execute("SELECT origin FROM config").fetchone()[0])
        except Exception:
            self.db.close()
            raise

    def close(self):
        self.db.close()

    @contextmanager
    def transaction(self, write=True):
        with self.db:
            self.db.execute("BEGIN IMMEDIATE" if write else "BEGIN")
            yield self.db

    def issue(self, hours):
        if type(hours) is not int or not 1 <= hours <= 168:
            raise ValueError("Enrollment window must be 1 to 168 hours")
        pid = secrets.token_hex(16)
        with self.transaction() as db:
            now = int(self.clock())
            db.execute("DELETE FROM pairs WHERE active=0 AND deadline<=?", (now,))
            if db.execute("SELECT count(*) FROM pairs").fetchone()[0] >= MAX_PAIRS:
                raise ValueError("Pair limit reached")
            deadline = now + hours*3600
            db.execute("INSERT INTO pairs(pid,deadline) VALUES(?,?)", (pid,deadline))
            answer = {"pair":pid, "enroll_before_unix":deadline}
            for side in ("A","B"):
                token = secrets.token_hex(32)
                db.execute("INSERT INTO identities(pid,side,verifier) VALUES(?,?,?)",
                           (pid,side,digest(token.encode("ascii"))))
                restricted = hmac.new(token.encode("ascii"),b"Lantahur/send/v3",hashlib.sha256).hexdigest()
                db.execute("INSERT INTO send_permissions VALUES(?,?,?)",
                           (digest(restricted.encode("ascii")),pid,side))
                answer[side] = f"{self.origin}#{side}#{token}"
        return answer

    def revoke(self, pid):
        if not re.fullmatch("[0-9a-f]{32}",pid):
            raise ValueError("Invalid pair identifier")
        with self.transaction() as db:
            count = db.execute("DELETE FROM pairs WHERE pid=?", (pid,)).rowcount
        return {"revoked":count}

    def expire(self):
        with self.transaction() as db:
            return db.execute("DELETE FROM pairs WHERE active=0 AND deadline<=?", (int(self.clock()),)).rowcount

    def stats(self):
        with self.transaction(False) as db:
            total,active = db.execute("SELECT count(*),coalesce(sum(active),0) FROM pairs").fetchone()
            rows,pending = db.execute("SELECT count(*),count(body) FROM frames").fetchone()
            used = db.execute("SELECT used FROM capacity").fetchone()[0]
            return dict(pairs=total,active=active,unique_frames=rows,pending=pending,pending_bytes=used)

    def verify(self):
        with self.transaction(False) as db:
            if db.execute("PRAGMA integrity_check").fetchall() != [("ok",)] or db.execute("PRAGMA foreign_key_check").fetchone():
                raise ValueError("SQLite integrity check failed")
            actual = db.execute("SELECT coalesce(sum(length(body)),0) FROM frames").fetchone()[0]
            if actual != db.execute("SELECT used FROM capacity").fetchone()[0]:
                raise ValueError("Capacity mismatch")
            if db.execute("""SELECT p.pid FROM pairs p LEFT JOIN identities i ON i.pid=p.pid
                           GROUP BY p.pid HAVING count(i.side)<>2 OR p.active<>(count(i.card)=2)""").fetchone():
                raise ValueError("Pair state mismatch")
            for body,receipt in db.execute("SELECT body,digest FROM frames WHERE body IS NOT NULL"):
                if digest(body) != receipt:
                    raise ValueError("Packet digest mismatch")
        return {"integrity":"ok"}

    def request(self, verifier, op, body):
        # Authorization and mutation share a transaction, including across revocation.
        with self.transaction(op != "next") as db:
            row = db.execute("""SELECT i.pid,i.side,i.card,p.active,p.deadline FROM identities i
                                JOIN pairs p USING(pid) WHERE i.verifier=?""", (verifier,)).fetchone()
            if not row and op=="send":
                row = db.execute("""SELECT i.pid,i.side,i.card,p.active,p.deadline FROM send_permissions s
                    JOIN identities i USING(pid,side) JOIN pairs p USING(pid) WHERE s.verifier=?""",
                    (verifier,)).fetchone()
                if row and (len(body)<31 or body[0]!=7):
                    return 400,b""
            if not row:
                return 401,b""
            pid,side,card,active,deadline = row
            if not active and self.clock() >= deadline:
                return 401,b""
            other = "B" if side == "A" else "A"
            if op == "pair":
                if not valid_card(side,body):
                    return 400,b""
                if card is not None and card != body:
                    return 409,b""
                if card is None:
                    db.execute("UPDATE identities SET card=? WHERE pid=? AND side=?", (body,pid,side))
                peer = db.execute("SELECT card FROM identities WHERE pid=? AND side=?", (pid,other)).fetchone()[0]
                if peer is None:
                    return 204,b""
                if not active:
                    db.execute("UPDATE pairs SET active=1 WHERE pid=?", (pid,))
                return 200,peer
            if not active:
                return 409,b""
            if op == "send":
                if not 2 <= len(body) <= MAX_PACKET or (body[0] not in (2,3) and not (body[0]==7 and len(body)>=31)):
                    return 400,b""
                receipt = digest(body)
                if db.execute("SELECT 1 FROM frames WHERE pid=? AND dest=? AND digest=?", (pid,other,receipt)).fetchone():
                    return 200,receipt
                count,used = db.execute("""SELECT count(*),coalesce(sum(length(body)),0)
                                           FROM frames WHERE pid=? AND dest=?""", (pid,other)).fetchone()
                if count >= MAX_FRAMES or used + len(body) > MAX_PENDING_BYTES:
                    return 429,b""
                if db.execute("SELECT used FROM capacity").fetchone()[0] + len(body) > MAX_TOTAL_BYTES:
                    return 503,b""
                db.execute("INSERT INTO frames(pid,dest,digest,body) VALUES(?,?,?,?)", (pid,other,receipt,body))
                return 201,receipt
            if op == "next" and not body:
                first = db.execute("""SELECT body FROM frames WHERE pid=? AND dest=?
                                       AND body IS NOT NULL ORDER BY seq LIMIT 1""", (pid,side)).fetchone()
                return (200,first[0]) if first else (204,b"")
            if op == "ack" and len(body) == 32:
                found = db.execute("""SELECT seq,body IS NULL FROM frames
                                      WHERE pid=? AND dest=? AND digest=?""", (pid,side,body)).fetchone()
                if not found:
                    return 404,b""
                if found[1]:
                    return 204,b""
                head = db.execute("""SELECT seq FROM frames WHERE pid=? AND dest=?
                                      AND body IS NOT NULL ORDER BY seq LIMIT 1""", (pid,side)).fetchone()
                if not head or head[0] != found[0]:
                    return 409,b""
                db.execute("UPDATE frames SET body=NULL WHERE seq=?",head)
                return 204,b""
            return 400,b""
