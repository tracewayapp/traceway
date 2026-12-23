"""Signal handling and multiple listener contracts."""
from http.server import BaseHTTPRequestHandler,ThreadingHTTPServer
import json
import os
from pathlib import Path
import secrets
import socket
import sqlite3
import subprocess
import tempfile
import threading
import time
import unittest
import zlib

from server import AT,Client,free_port,iso,serve
from sessions import session, event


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

    def test_recording_is_readable_after_immediate_stop(self):
        sid = session(1)
        with serve(os.environ['SERVER'], self.path, self.secret) as c:
            c.register(framework='react')
            token, project = c.token, c.project
            start = event('session.start', sid, AT)
            c.call('POST', 'otel/v1/logs',
                   dict(resourceLogs=[dict(scopeLogs=[dict(logRecords=[start])])]), token=c.ingest)
            segments = [dict(sessionId=sid, segmentIndex=i, endedAt=iso(AT+i+1),
                             events=[dict(type=3, timestamp=(AT+i+1)*1000, data=dict(id=i, source=2))])
                        for i in range(4)]
            c.call('POST', 'recordings', dict(segments=segments), token=c.ingest)
        with serve(os.getenv('RESTART') or os.environ['SERVER'], self.path, self.secret) as c:
            c.token, c.project = token, project
            recording = c.call('GET', f'sessions/{sid}/recording?startedAt={iso(AT)}', scoped=True)
            self.assertEqual([e['data']['id'] for e in recording['events']], list(range(4)))

    def test_ports(self):
        blocked=self.enterContext(socket.socket())
        blocked.bind(('127.0.0.1',0))
        blocked.listen()
        extra=free_port()
        with serve(os.environ['SERVER'],self.path,self.secret,settings={'PORTS':f'{blocked.getsockname()[1]}, , {{port}}, {extra}'}) as c:
            c.register()
            other=Client(extra)
            self.addCleanup(other.conn.close)
            self.assertEqual(other.call('GET','has-organizations'),c.call('GET','has-organizations'))

    def hold_migrations(self):
        """Both servers wait for the same lock before they migrate."""
        db=json.loads(os.getenv('TEST_DATABASES','{}'))
        if db.get('DB_TYPE')!='postgres':
            lock=self.enterContext(sqlite3.connect(self.path/'traceway.db',isolation_level=None))
            lock.execute('BEGIN EXCLUSIVE')
            return lock.rollback
        key=zlib.crc32(b'public\0schema_migrations\0'+db['POSTGRES_DATABASE'].encode())*1486364155%2**32
        psql=['psql','-XqAt','-h',db['POSTGRES_HOST'],'-p',db['POSTGRES_PORT'],'-U',db['POSTGRES_USERNAME'],'-d',db['POSTGRES_DATABASE']]
        lock=subprocess.Popen(psql,stdin=subprocess.PIPE,stdout=subprocess.PIPE,text=True,bufsize=1,
                              env=dict(os.environ,PGPASSWORD=db['POSTGRES_PASSWORD']))
        self.addCleanup(lock.stdout.close)
        self.addCleanup(lock.communicate)
        lock.stdin.write(f"SELECT 'held' FROM (SELECT pg_advisory_lock({key})) l;\n")
        self.assertEqual(lock.stdout.readline(),'held\n')
        return lambda: lock.stdin.write('\\q\n')

    def test_closed_while_migrating(self):
        """A client is refused at once and goes to another instance, not left waiting for the migrations."""
        port,errors=free_port(),[]
        release=self.hold_migrations()
        def knock():
            end=time.monotonic()+3
            while time.monotonic()<end:
                try:
                    socket.create_connection(('127.0.0.1',port),timeout=1).close()
                    errors.append('connected')
                except OSError as e:
                    errors.append(type(e).__name__)
                time.sleep(.05)
            release()
        thread=threading.Thread(target=knock)
        thread.start()
        self.addCleanup(thread.join)
        with serve(os.environ['SERVER'],self.path,self.secret,settings={'PORTS':f'{port},{{port}}'}):
            self.assertEqual(set(errors),{'ConnectionRefusedError'})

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
