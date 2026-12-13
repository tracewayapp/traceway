"""Signal handling and multiple listener contracts."""
from http.server import BaseHTTPRequestHandler,ThreadingHTTPServer
import os
from pathlib import Path
import secrets
import socket
import sqlite3
import tempfile
import threading
import unittest

from server import Client,serve


class Target(BaseHTTPRequestHandler):
    def log_message(self,*args):
        pass

    def request_started(self):
        self.server.arrivals[self.command].set()
        if self.server.release.wait(15):
            self.send_response(204)
            self.end_headers()

    do_GET = request_started
    do_POST = request_started


class Shutdown(unittest.TestCase):
    def setUp(self):
        self.path=Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.secret=secrets.token_hex(32)

    def test_ports(self):
        blocked=self.enterContext(socket.socket())
        blocked.bind(('127.0.0.1',0))
        blocked.listen()
        with socket.socket() as sock:
            sock.bind(('127.0.0.1',0))
            extra=sock.getsockname()[1]
        with serve(os.environ['SERVER'],self.path,self.secret,settings={'PORTS':f'{blocked.getsockname()[1]}, , {{port}}, {extra}'}) as c:
            c.register()
            other=Client(extra)
            self.addCleanup(other.conn.close)
            self.assertEqual(other.call('GET','has-organizations'),c.call('GET','has-organizations'))

    def test_handoff(self):
        target=self.enterContext(ThreadingHTTPServer(('127.0.0.1',0),Target))
        target.release=threading.Event()
        target.arrivals={k:threading.Event() for k in ('GET','POST')}
        threading.Thread(target=target.serve_forever,args=(.01,),daemon=True).start()
        self.addCleanup(target.shutdown)
        self.addCleanup(target.release.set)
        with serve(os.environ['SERVER'],self.path,self.secret) as c:
            c.register()
            for method in target.arrivals:
                cfg=dict(name=method,checkType='http',intervalSeconds=3600,timeoutSeconds=30,
                         failureThreshold=1,config=dict(url=f'http://127.0.0.1:{target.server_port}',method=method))
                c.call('POST','synthetics/checks',cfg,status=201,scoped=True)
        # Both checks are due on the first scheduler tick, so the first batch can claim both together.
        with serve(os.environ['SERVER'],self.path,self.secret,settings={"SYNTHETICS_POLL_SECONDS":"5"}):
            for method,ev in target.arrivals.items():
                self.assertTrue(ev.wait(12),method)
        with sqlite3.connect(self.path/'traceway.db') as db:
            rows={k:(s,owner,at) for k,s,owner,at in db.execute(
                "SELECT c.name,r.status,r.claimed_by,r.claimed_at FROM check_runs r JOIN synthetic_checks c ON c.id=r.check_id")}
        self.assertEqual(rows['GET'][0],'queued')
        self.assertTrue(rows['GET'][1])
        self.assertIsNone(rows['GET'][2])
        self.assertEqual(rows['POST'][0],'claimed')
        self.assertTrue(rows['POST'][1])
        for v in target.arrivals.values():
            v.clear()
        target.release.set()
        with serve(os.environ['SERVER'],self.path,self.secret,settings={"SYNTHETICS_POLL_SECONDS":"5"}):
            self.assertTrue(target.arrivals['GET'].wait(5))
            self.assertFalse(target.arrivals['POST'].wait(.3))


if __name__ == '__main__':
    unittest.main()
