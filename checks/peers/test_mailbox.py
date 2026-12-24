"""Run with python3 checks/peers/test_mailbox.py. No external services."""
import concurrent.futures
import hashlib
import hmac
import http.client
from pathlib import Path
import secrets
import ssl
import subprocess
import sys
import tempfile
import time
import unittest
import runpy

# Avoid resolving the Python standard library's mailbox module.
_module = runpy.run_path(str(Path(__file__).with_name("mailbox.py")))
initialize, MAX_PACKET, MARKERS = (_module[k] for k in ("initialize", "MAX_PACKET", "MARKERS"))

class MailboxTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.TemporaryDirectory()
        cls.root = Path(cls.tmp.name)
        initialize(cls.root)
        subprocess.run(["openssl","req","-x509","-newkey","rsa:2048","-nodes","-days","1",
                        "-subj","/CN=localhost","-addext","subjectAltName=IP:127.0.0.1",
                        "-keyout",str(cls.root/"key.pem"),"-out",str(cls.root/"cert.pem")],
                       check=True, stderr=subprocess.DEVNULL)
        cls.tls = ssl.create_default_context(cafile=str(cls.root/"cert.pem"))

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def start(self):
        marker = self.root/"ready"
        marker.unlink(missing_ok=True)
        self.process=subprocess.Popen([sys.executable,str(Path(__file__).with_name("mailbox.py")),
                                       "serve",str(self.root),"0"])
        for _ in range(250):
            if marker.exists() and marker.read_text():
                self.port=int(marker.read_text())
                return
            time.sleep(0.02)
        self.fail("Relay startup timed out")

    def stop(self):
        self.process.kill()
        self.process.wait(5)

    def setUp(self):
        (self.root/"queue.sqlite").unlink(missing_ok=True)
        self.start()

    def tearDown(self):
        self.stop()

    def call(self,who,path,body=b"",tls=None):
        conn=http.client.HTTPSConnection("127.0.0.1",self.port,context=tls or self.tls,timeout=8)
        try:
            secret=(self.root/who).read_text() if who in ("A","B") else "invalid"
            if who=="locked":
                secret=hmac.new((self.root/"A").read_bytes(),b"Lantahur/send/v3",hashlib.sha256).hexdigest()
            conn.request("POST","/"+path,body,{"Authorization":"Bearer "+secret})
            answer=conn.getresponse()
            return answer.status,answer.read()
        finally:
            conn.close()

    def test_send_only(self):
        for operation in ["ack","next","pair","send/","send?op=next"]:
            self.assertEqual(self.call("locked",operation,b"x"*32),(401,b""))
        packet=secrets.token_bytes(128)
        receipt=hashlib.sha256(packet).digest()
        self.assertEqual(self.call("locked","send",packet),(201,receipt))
        self.assertEqual(self.call("B","next"),(200,packet))
        self.assertEqual(self.call("B","ack",receipt),(204,b""))
        self.stop()
        self.start()
        self.assertEqual(self.call("locked","send",packet),(200,receipt))
        self.assertEqual(self.call("B","next"),(204,b""))

    def test_pairing_cards(self):
        a,b=secrets.token_bytes(33),secrets.token_bytes(1700)
        self.assertEqual(self.call("X","pair",a),(401,b""))
        self.assertEqual(self.call("B","pair",a),(400,b""))
        self.assertEqual(self.call("A","pair",b),(400,b""))
        self.assertEqual(self.call("A","pair",a),(204,b""))
        self.assertEqual(self.call("A","pair",secrets.token_bytes(33)),(409,b""))
        self.assertEqual(self.call("B","pair",b),(200,a))
        self.stop()
        self.start()
        self.assertEqual(self.call("B","pair",secrets.token_bytes(1711)),(409,b""))
        self.assertEqual(self.call("A","pair",a),(200,b))
        self.assertEqual(self.call("B","pair",b),(200,a))

    def test_crash_replay_receipts(self):
        data=secrets.token_bytes(512)
        digest=hashlib.sha256(data).digest()
        self.assertEqual(self.call("A","send",data),(201,digest))
        self.stop()
        self.start()
        self.assertEqual(self.call("A","send",data),(200,digest))
        self.assertEqual(self.call("A","next"),(204,b""))
        self.assertEqual(self.call("A","ack",digest)[0],404)
        for _ in range(2):
            self.assertEqual(self.call("B","next"),(200,data))
        for _ in range(2):
            self.assertEqual(self.call("B","ack",digest)[0],204)
        self.stop()
        self.start()
        self.assertEqual(self.call("A","send",data),(200,digest))
        self.assertEqual(self.call("B","next")[0],204)

    def test_auth_and_tls(self):
        with self.assertRaises(ssl.SSLCertVerificationError):
            self.call("A","next",tls=ssl.create_default_context())
        for route in ("send","ack","next"):
            self.assertEqual(self.call("bad",route)[0],401)

    def test_validation(self):
        for marker in MARKERS:
            self.assertEqual(self.call("A","send",marker)[0],400)
        self.assertEqual(self.call("A","send",bytes(MAX_PACKET+1))[0],413)
        self.assertEqual(self.call("A","send",b"")[0],400)
        self.assertEqual(self.call("A","ack",b"X")[0],400)
        self.assertEqual(self.call("B","next")[0],204)

    def test_receipt_limit_keeps_retry_safe(self):
        store=_module["Inbox"](self.root)
        for i in range(_module["MAX_ROWS"]):
            code,digest=store.transact("A","/send",i.to_bytes(2,"big"))
            self.assertEqual(code,201)
            self.assertEqual(store.transact("B","/ack",digest)[0],204)
        self.assertEqual(self.call("A","send",b"overflow")[0],429)
        self.assertEqual(self.call("A","send",bytes(2))[0],200)
        self.assertEqual(self.call("B","next")[0],204)
        self.assertEqual(self.call("B","send",bytes(2))[0],201)

    def test_fifo_and_concurrent_retry(self):
        first,second=secrets.token_bytes(MAX_PACKET),secrets.token_bytes(30)
        with concurrent.futures.ThreadPoolExecutor(max_workers=4) as pool:
            codes=list(pool.map(lambda _:self.call("B","send",first)[0],range(8)))
        self.assertEqual(sorted(codes),[200]*7+[201])
        self.assertEqual(self.call("B","send",second)[0],201)
        for data in (first, second):
            self.assertEqual(self.call("A","next"),(200,data))
            self.assertEqual(self.call("A","ack",hashlib.sha256(data).digest())[0],204)
        self.assertEqual(self.call("A","next")[0],204)

if __name__=="__main__":
    unittest.main(verbosity=2)
