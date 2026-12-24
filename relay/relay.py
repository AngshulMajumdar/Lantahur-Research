"""Loopback HTTPS service and local operator commands for Lantahur Pilot."""
import argparse
import asyncio
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
import json
import logging
import os
from pathlib import Path
import re
import signal
import sqlite3
import ssl
import sys
import time

from aiohttp import web
from storage import Store, MAX_PACKET, digest, initialize

LIMITS = {"/pair":4096, "/send":MAX_PACKET, "/next":0, "/ack":32}
TOKEN = re.compile(r"Bearer ([0-9a-f]{64})")


class Buckets:
    """Bound per-credential bursts without keeping unbounded input strings."""
    def __init__(self):
        self.values = {}

    def allow(self, key):
        now = time.monotonic()
        left,then = self.values.get(key,(96,now))
        left = min(96, left+24*(now-then))
        if left < 1:
            return False
        if len(self.values) >= 1024 and key not in self.values:
            self.values.pop(next(iter(self.values)))
        self.values[key] = (left-1,now)
        return True


def response(code, data=b""):
    headers = {"Cache-Control":"no-store","X-Content-Type-Options":"nosniff"}
    if code in (429,503):
        headers["Retry-After"] = "5"
    result = web.Response(status=code,body=data,content_type="application/octet-stream",headers=headers)
    if code >= 400:
        result.force_close()
    return result


class Service:
    def __init__(self, store, executor):
        self.store = store
        self.executor = executor
        self.buckets = Buckets()
        self.slots = asyncio.Semaphore(64)

    async def call(self, method, *args):
        return await asyncio.get_running_loop().run_in_executor(self.executor,method,*args)

    async def handle(self, req):
        if req.method != "POST" or req.raw_path not in LIMITS:
            return response(404)
        auth = req.headers.getall("Authorization",[])
        token = TOKEN.fullmatch(auth[0]) if len(auth)==1 else None
        if not token:
            return response(401)
        key = digest(token[1].encode("ascii"))
        if not self.buckets.allow(key):
            return response(429)
        if "Content-Encoding" in req.headers or req.content_type != "application/octet-stream":
            return response(415)
        if req.content_length is None or "Transfer-Encoding" in req.headers:
            return response(411)
        if req.content_length > LIMITS[req.raw_path]:
            return response(413)
        if self.slots.locked():
            return response(503)
        async with self.slots:
            try:
                data = b""
                if req.content_length:
                    data = await asyncio.wait_for(req.content.readexactly(req.content_length),timeout=6)
                status,body = await self.call(self.store.request,key,req.raw_path[1:],data)
            except (asyncio.TimeoutError,asyncio.IncompleteReadError,ConnectionError):
                return response(408)
            except sqlite3.Error:
                logging.error("Storage unavailable")
                return response(503)
            return response(status,body)


async def run(args):
    tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    tls.minimum_version = ssl.TLSVersion.TLSv1_2
    tls.load_cert_chain(args.cert,args.key)
    loop = asyncio.get_running_loop()
    stop = asyncio.Event()
    for sig in (signal.SIGTERM,signal.SIGINT):
        loop.add_signal_handler(sig,stop.set)
    with ThreadPoolExecutor(max_workers=1) as executor:
        store = await loop.run_in_executor(executor,Store,args.state)
        service = Service(store,executor)
        runner = None
        try:
            await service.call(store.expire)
            await service.call(store.verify)
            app = web.Application(client_max_size=MAX_PACKET+1)
            app.router.add_route("*","/{tail:.*}",service.handle)
            runner = web.AppRunner(app,access_log=None,auto_decompress=False,
                                   keepalive_timeout=10,max_line_size=2048,max_field_size=2048,
                                   max_headers=32,shutdown_timeout=8)
            await runner.setup()
            site = web.TCPSite(runner,"127.0.0.1",args.port,ssl_context=tls,backlog=64)
            await site.start()
            print(json.dumps({"host":"127.0.0.1","port":runner.addresses[0][1]}),flush=True)
            while not stop.is_set():
                try:
                    await asyncio.wait_for(stop.wait(),timeout=60)
                except asyncio.TimeoutError:
                    await service.call(store.expire)
        finally:
            if runner:
                await runner.cleanup()
            await service.call(store.close)


def main():
    os.umask(0o077)
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--state",type=Path,required=True)
    sub = p.add_subparsers(dest="action",required=True)
    sub.add_parser("init").add_argument("--origin",required=True)
    sub.add_parser("issue",help="Print two private invitations once").add_argument("--hours",type=int,default=24)
    sub.add_parser("revoke").add_argument("pair")
    for action in ("stats","verify","expire"):
        sub.add_parser(action)
    server = sub.add_parser("serve")
    server.add_argument("--cert",type=Path,required=True)
    server.add_argument("--key",type=Path,required=True)
    server.add_argument("--port",type=int,default=18443)
    args = p.parse_args()
    if args.action == "serve":
        if not 0 <= args.port <= 65535:
            p.error("Invalid port")
        asyncio.run(run(args))
        return
    if args.action == "init":
        initialize(args.state,args.origin)
        print(json.dumps({"initialized":True}))
        return
    with closing(Store(args.state)) as store:
        if args.action == "issue":
            result = store.issue(args.hours)
        elif args.action == "revoke":
            result = store.revoke(args.pair)
        elif args.action == "expire":
            result = {"expired":store.expire()}
        else:
            result = getattr(store,args.action)()
        print(json.dumps(result))


if __name__ == "__main__":
    try:
        main()
    except (OSError,ValueError,sqlite3.Error,RuntimeError) as exc:
        print(f"Relay command failed ({type(exc).__name__}): {exc}", file=sys.stderr)
        sys.exit(1)
