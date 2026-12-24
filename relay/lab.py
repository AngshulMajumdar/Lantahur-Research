"""Disposable TLS process harness. Invitations and test keys stay in the temporary fixture."""
import http.client
import json
from pathlib import Path
import secrets
import selectors
import ssl
import struct
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parent


def card(side):
    def ec():
        return b"\x05"+secrets.token_bytes(32)
    if side == "A":
        return ec()
    parts = [ec(),ec(),ec(),secrets.token_bytes(64),secrets.token_bytes(1569),secrets.token_bytes(64)]
    return struct.pack(">BI",1,612) + b"".join(struct.pack(">H",len(p))+p for p in parts)


class Lab:
    def __init__(self):
        self.temp = tempfile.TemporaryDirectory()
        self.root = Path(self.temp.name)
        self.state = self.root/"state"
        self.prefix = [sys.executable,"-B",str(ROOT/"relay.py"),"--state",str(self.state)]
        self.cert = self.root/"cert.pem"
        self.key = self.root/"key.pem"
        self.log = self.root/"log"
        self.proc = None
        self.port = 0

    def operator(self, *args):
        output = subprocess.check_output(self.prefix + list(args),timeout=12)
        return json.loads(output)

    def __enter__(self):
        try:
            subprocess.run(["openssl","req","-x509","-newkey","rsa:2048","-nodes","-days","1",
                            "-subj","/CN=localhost","-addext","subjectAltName=IP:127.0.0.1",
                            "-keyout",str(self.key),"-out",str(self.cert)],
                           check=True,stderr=subprocess.DEVNULL,timeout=20)
            self.tls = ssl.create_default_context(cafile=str(self.cert))
            self.operator("init","--origin","https://pilot.invalid")
            self.start()
            return self
        except BaseException:
            self.__exit__(None,None,None)
            raise

    def __exit__(self,*args):
        try:
            self.stop()
        finally:
            self.temp.cleanup()

    def start(self):
        if self.proc is not None:
            raise RuntimeError("Already running")
        with self.log.open("ab") as log:
            self.proc = subprocess.Popen(self.prefix+["serve","--port",str(self.port),
                "--cert",str(self.cert),"--key",str(self.key)],stdout=subprocess.PIPE,stderr=log)
        with selectors.DefaultSelector() as sel:
            sel.register(self.proc.stdout,selectors.EVENT_READ)
            if not sel.select(12):
                raise TimeoutError("Relay startup timed out")
            line = self.proc.stdout.readline()
        if not line:
            raise RuntimeError(self.log.read_text()[-600:])
        addr = json.loads(line)
        if addr["host"] != "127.0.0.1":
            raise RuntimeError("Unexpected bind address")
        self.port = addr["port"]

    def stop(self, crash=False):
        if self.proc is None:
            return
        p,self.proc = self.proc,None
        try:
            if crash:
                p.kill()
            else:
                p.terminate()
            p.wait(timeout=12)
            if not crash and p.returncode != 0:
                raise RuntimeError(f"Server exited with {p.returncode}")
        finally:
            if p.poll() is None:
                p.kill()
                p.wait()
            p.stdout.close()

    def restart(self):
        self.stop(crash=True)
        self.start()

    def issue(self):
        invite = self.operator("issue")
        for side in ("A","B"):
            origin,role,key = invite[side].split("#")
            if origin != "https://pilot.invalid" or role != side or len(key)!=64:
                raise ValueError("Malformed invitation")
            invite[side] = key
        return invite

    def post(self, token, op, body=b"", extra=None, method="POST", tls=None):
        headers = {"Content-Type":"application/octet-stream"}
        if token is not None:
            headers["Authorization"] = "Bearer "+token
        headers.update(extra or {})
        conn = http.client.HTTPSConnection("127.0.0.1",self.port,context=tls or self.tls,timeout=10)
        try:
            conn.request(method,"/"+op,body,headers)
            resp = conn.getresponse()
            payload = resp.read(65537)
            if len(payload)>65536 or resp.getheader("Cache-Control") != "no-store":
                raise RuntimeError("Bad reply size or cache policy")
            return resp.status,payload
        finally:
            conn.close()

    def register(self, invite):
        a,b = card("A"),card("B")
        for side,body,expected in (("A",a,(204,b"")),("B",b,(200,a)),("A",a,(200,b))):
            if self.post(invite[side],"pair",body) != expected:
                raise RuntimeError("Registration mismatch")
        return a,b
