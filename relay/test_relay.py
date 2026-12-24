"""Server and wire tests. The bytes below are test fixtures, not Signal sessions."""
import concurrent.futures
from pathlib import Path
import secrets
import sqlite3
import ssl
import tempfile
import unittest
from unittest.mock import patch

import storage
from storage import Store, digest, initialize, MAX_PACKET
from lab import Lab, card


def frame(n=220):
    return b"\x02"+secrets.token_bytes(n-1)


class DatabaseTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.now = 1000
        initialize(self.root,"https://pilot.invalid")
        self.store = Store(self.root,lambda:self.now)
        self.addCleanup(self.store.close)

    def pair(self):
        invite = self.store.issue(1)
        keys = [digest(invite[s].split("#")[2].encode()) for s in ("A","B")]
        self.assertEqual(self.store.request(keys[0],"pair",card("A"))[0],204)
        self.assertEqual(self.store.request(keys[1],"pair",card("B"))[0],200)
        return keys

    def test_restricted_delivery_and_revoke(self):
        import hmac
        x=self.store.issue(1)
        token=x["A"].split("#")[2].encode()
        a=digest(token)
        b=digest(x["B"].split("#")[2].encode())
        out=digest(hmac.new(token,b"Lantahur/send/v3","sha256").hexdigest().encode())
        packet=bytes([7])+secrets.token_bytes(80)
        self.assertEqual(self.store.request(out,"send",packet)[0],409)
        self.store.request(a,"pair",card("A"))
        self.store.request(b,"pair",card("B"))
        for op in ("next","pair","ack"):
            self.assertEqual(self.store.request(out,op,b"")[0],401)
        self.assertEqual(self.store.request(out,"send",frame())[0],400)
        self.assertEqual(self.store.request(out,"send",packet)[0],201)
        self.assertEqual(self.store.request(b,"next",b""),(200,packet))
        self.assertEqual(self.store.request(b,"ack",digest(packet))[0],204)
        self.assertEqual(self.store.request(out,"send",packet)[0],200)
        self.store.revoke(x["pair"])
        self.assertEqual(self.store.request(out,"send",packet)[0],401)

    def test_init_never_overwrites_state(self):
        self.pair()
        with self.assertRaises(FileExistsError):
            initialize(self.root,"https://second.invalid")
        with self.assertRaises((ValueError,FileNotFoundError)):
            Store(self.root/"absent")
        self.assertEqual(self.store.stats()["pairs"],1)

    def test_origin_and_lease_validation(self):
        for addr in ("http://server.invalid","https://example.invalid:443","https://a..b.test",
                     "https://abc.invalid/","https://user@host.invalid","https://127.0.0.1"):
            with self.assertRaises(ValueError):
                storage.canonical_origin(addr)
        for n in (-1,0,169,1.5):
            with self.assertRaises(ValueError):
                self.store.issue(n)

    def test_registration_expiry_and_established_pair(self):
        a,b = self.pair()
        other = self.store.issue(1)
        x,y = (digest(other[k].split("#")[2].encode()) for k in ("A","B"))
        self.assertEqual(self.store.request(x,"pair",card("A"))[0],204)
        self.now += 3600
        self.assertEqual(self.store.request(y,"pair",card("B"))[0],401)
        self.assertEqual(self.store.request(x,"next",b"")[0],401)
        self.assertEqual(self.store.expire(),1)
        self.assertEqual(self.store.request(a,"send",frame())[0],201)
        self.assertEqual(self.store.request(b,"next",b"")[0],200)

    def test_quota_retry_and_release(self):
        a,b = self.pair()
        data = frame(200)
        with patch.object(storage,"MAX_PENDING_BYTES",200):
            self.assertEqual(self.store.request(a,"send",data)[0],201)
            self.assertEqual(self.store.request(a,"send",frame())[0],429)
            self.assertEqual(self.store.request(a,"send",data)[0],200)
            self.assertEqual(self.store.request(b,"ack",digest(data))[0],204)
            self.assertEqual(self.store.request(a,"send",frame(200))[0],201)
        with patch.object(storage,"MAX_FRAMES",2):
            self.assertEqual(self.store.request(a,"send",frame())[0],429)
            self.assertEqual(self.store.request(a,"send",data)[0],200)
        with patch.object(storage,"MAX_TOTAL_BYTES",200):
            self.assertEqual(self.store.request(b,"send",frame())[0],503)
        self.assertEqual(self.store.stats()["pending_bytes"],200)
        self.store.verify()

    def test_pair_capacity(self):
        with patch.object(storage,"MAX_PAIRS",1):
            first = self.store.issue(1)
            with self.assertRaises(ValueError):
                self.store.issue(1)
            self.store.revoke(first["pair"])
            self.store.issue(1)

    def test_corruption_refuses_verification(self):
        a,_ = self.pair()
        self.store.request(a,"send",frame())
        self.store.db.execute("UPDATE frames SET body=randomblob(length(body))")
        with self.assertRaisesRegex(ValueError,"digest mismatch"):
            self.store.verify()

    def test_partial_write_rolls_back(self):
        a,b = self.pair()
        self.store.db.execute("""CREATE TRIGGER fail_after_insert AFTER INSERT ON frames
                                BEGIN SELECT RAISE(ABORT,'simulated fault'); END""")
        with self.assertRaises(sqlite3.IntegrityError):
            self.store.request(a,"send",frame())
        self.assertEqual(self.store.stats()["pending_bytes"],0)
        self.assertEqual(self.store.request(b,"next",b"")[0],204)
        self.store.verify()


class WireTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.env = cls.enterClassContext(Lab())

    def setUp(self):
        self.invite = self.env.issue()
        self.addCleanup(self.env.operator,"revoke",self.invite["pair"])
        self.a,self.b = self.invite["A"],self.invite["B"]
        self.post = self.env.post

    def test_https_and_authorization(self):
        with self.assertRaises(ssl.SSLCertVerificationError):
            self.post(self.a,"next",tls=ssl.create_default_context())
        for key in (None,"fake",secrets.token_hex(32)):
            for op in ("pair","send","next","ack"):
                self.assertEqual(self.post(key,op),(401,b""))
        self.assertEqual(self.post(self.a,"next?x=1")[0],404)
        self.assertEqual(self.post(self.a,"next",method="GET")[0],404)
        self.assertEqual(self.post(self.a,"next",extra={"Content-Encoding":"gzip"})[0],415)
        self.assertEqual(self.post(self.a,"send",b"x",extra={"Content-Type":"text/plain"})[0],415)
        self.assertEqual(self.post(self.a,"admin")[0],404)

    def test_pre_enrollment_guards(self):
        for op in ("send","next","ack"):
            self.assertEqual(self.post(self.a,op)[0],409)
        bad = [card("A"),card("B")[:-1],card("B")+b"x",bytes(1600)]
        for value in bad:
            self.assertEqual(self.post(self.b,"pair",value)[0],400)
        self.assertEqual(self.post(self.a,"pair",bytes(33))[0],400)
        self.assertEqual(self.post(self.b,"pair",card("B"))[0],204)
        self.assertEqual(self.post(self.a,"send",frame())[0],409)

    def test_immutable_cards_after_crash(self):
        a,b=self.env.register(self.invite)
        self.env.restart()
        self.assertEqual(self.post(self.a,"pair",a),(200,b))
        self.assertEqual(self.post(self.b,"pair",b),(200,a))
        self.assertEqual(self.post(self.a,"pair",card("A"))[0],409)
        self.assertEqual(self.post(self.b,"pair",card("B"))[0],409)

    def test_packet_limits(self):
        self.env.register(self.invite)
        for data,code in ((b"",400),(b"\x03",400),(b"plain text",400),(frame(MAX_PACKET+1),413)):
            self.assertEqual(self.post(self.a,"send",data)[0],code)
        big=frame(MAX_PACKET)
        self.assertEqual(self.post(self.a,"send",big),(201,digest(big)))
        self.assertEqual(self.post(self.b,"next"),(200,big))
        self.assertEqual(self.post(self.b,"ack",b"z"*31)[0],400)
        self.assertEqual(self.post(self.b,"next",b"x")[0],413)

    def test_ack_order_and_restart(self):
        self.env.register(self.invite)
        p,q = frame(),frame()
        for data in (p,q):
            self.assertEqual(self.post(self.a,"send",data),(201,digest(data)))
        self.assertEqual(self.post(self.b,"next"),(200,p))
        self.env.restart()
        self.assertEqual(self.post(self.b,"ack",digest(q))[0],409)
        self.assertEqual(self.post(self.a,"ack",digest(p))[0],404)
        self.assertEqual(self.post(self.b,"next"),(200,p))
        self.assertEqual(self.post(self.b,"ack",digest(p))[0],204)
        self.env.restart()
        self.assertEqual(self.post(self.a,"send",p),(200,digest(p)))
        self.assertEqual(self.post(self.b,"ack",digest(p))[0],204)
        self.assertEqual(self.post(self.b,"next"),(200,q))
        self.assertEqual(self.post(self.b,"ack",digest(q))[0],204)
        self.assertEqual(self.post(self.b,"next"),(204,b""))
        self.assertEqual(self.env.operator("verify"),{"integrity":"ok"})

    def test_pair_isolation_and_online_revocation(self):
        other = self.env.issue()
        self.addCleanup(self.env.operator,"revoke",other["pair"])
        self.env.register(self.invite)
        self.env.register(other)
        packet = frame()
        self.assertEqual(self.post(self.a,"send",packet)[0],201)
        self.assertEqual(self.post(other["B"],"next")[0],204)
        self.assertEqual(self.post(other["B"],"ack",digest(packet))[0],404)
        self.assertEqual(self.post(other["A"],"send",packet)[0],201)
        self.assertEqual(self.env.operator("revoke",self.invite["pair"]),{"revoked":1})
        for key in (self.a,self.b):
            self.assertEqual(self.post(key,"next")[0],401)
        self.assertEqual(self.post(other["B"],"next"),(200,packet))
        self.assertEqual(self.env.operator("stats")["pending_bytes"],len(packet))
        self.assertEqual(self.env.operator("verify"),{"integrity":"ok"})

    def test_concurrent_identical_sends(self):
        self.env.register(self.invite)
        data = frame()
        with concurrent.futures.ThreadPoolExecutor(max_workers=12) as pool:
            answers = list(pool.map(lambda _: self.post(self.a,"send",data),range(32)))
        self.assertEqual(answers.count((201,digest(data))),1)
        self.assertEqual(answers.count((200,digest(data))),31)
        self.assertEqual(self.post(self.b,"ack",digest(data))[0],204)
        self.assertEqual(self.post(self.b,"next")[0],204)

    def test_concurrent_registration_selects_one_card(self):
        a1,a2=card("A"),card("A")
        with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
            replies=list(pool.map(lambda x:self.post(self.a,"pair",x),[a1,a2]))
        self.assertCountEqual(replies,[(204,b""),(409,b"")])
        winner=(a1,a2)[replies.index((204,b""))]
        self.assertEqual(self.post(self.b,"pair",card("B")),(200,winner))

    def test_revocation_survives_restart(self):
        self.env.register(self.invite)
        self.post(self.b,"send",frame())
        self.assertEqual(self.env.operator("revoke",self.invite["pair"]),{"revoked":1})
        self.env.restart()
        self.assertEqual(self.post(self.a,"next"),(401,b""))
        self.assertEqual(self.post(self.b,"pair",card("B")),(401,b""))
        self.assertEqual(self.env.operator("stats")["pending"],0)
        self.assertEqual(self.env.operator("verify"),{"integrity":"ok"})

    def test_no_raw_bearer_in_state_or_logs(self):
        self.env.register(self.invite)
        self.post(self.a,"send",frame())
        for path in [*self.env.state.glob("*"), self.env.log]:
            contents=path.read_bytes()
            for key in (self.a,self.b):
                self.assertNotIn(key.encode(),contents)
            self.assertNotIn(b"Bearer ",contents)


if __name__ == "__main__":
    unittest.main(verbosity=2)
