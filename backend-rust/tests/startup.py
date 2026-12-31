"""Non-HTTP contracts checked across shutdown and restart."""
import contextlib
import os
from pathlib import Path
import secrets
import sqlite3
import json
import tempfile
import time
import unittest
import uuid

from server import serve, logs, AT, PAGE, iso


class Startup(unittest.TestCase):
    def setUp(self):
        self.home = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.secret = secrets.token_hex(32)
        self.config = self.home/'bootstrap.yml'

    def run_server(self, **settings):
        return serve(os.environ['SERVER'], self.home, self.secret, settings=settings)

    def test_bootstrap(self):
        self.config.write_text("""
organization:
  name: "  Store "
users:
  - {email: owner@example.com, role: owner, password: test-1234}
  - {email: dev@example.com, name: Developer, role: readonly, password: test-5678}
projects:
  - {name: Orders, token: checkout-1234567}
  - {name: Shop, framework: react, sourceMapToken: map-abcd-1234567}
""")
        for _ in range(2):
            with self.run_server(BOOTSTRAP_FILE=str(self.config)) as c:
                a = c.call('POST','login',dict(email='owner@example.com',password='test-1234'))
                self.assertEqual(a['user']['name'],'owner')
                self.assertEqual(a['organizations'][0]['name'],'Store')
                self.assertEqual(a['organizations'][0]['timezone'],'UTC')
                self.assertEqual(len(a['projects']),2)
                projects = {p['name']:p for p in a['projects']}
                self.assertEqual(projects['Orders']['framework'],'opentelemetry')
                self.assertEqual(projects['Orders']['token'],'checkout-1234567')
                self.assertEqual(projects['Shop']['sourceMapToken'],'map-abcd-1234567')
                c.call('POST','otel/v1/logs',logs(1),token='checkout-1234567')
                b = c.call('POST','login',dict(email='dev@example.com',password='test-5678'))
                self.assertTrue(all(p['role']=='readonly' and 'sourceMapToken' not in p for p in b['projects']))
                self.config.write_text('broken: [')

    def test_reject(self):
        config = """organization: {name: Shop}
users: [{email: test@example.com, role: owner, password: test-1234}]
projects: [{name: Shop, token: aaaaaaabbbbbbbbb}]
"""
        for broken in [config+'unknown: true',config+'---\n{}',config.replace('owner','admin'),
                       config.replace('aaaaaaabbbbbbbbb','too-short'), config.replace('test-1234','pw')]:
            self.config.write_text(broken)
            with self.assertRaises(RuntimeError):
                with self.run_server(BOOTSTRAP_FILE=str(self.config)):
                    self.fail('accepted invalid bootstrap')
        self.config.write_text(config.replace('owner','admin').replace('test-1234','pw').replace('Shop}','Shop, timezone: Moon}'))
        with self.assertRaises(RuntimeError) as failed, self.run_server(BOOTSTRAP_FILE=str(self.config)):
            pass
        for part in ('organization.timezone','owner','users[0]'):
            self.assertIn(part,str(failed.exception))
        with self.run_server() as c:
            c.register()

    def test_compaction(self):
        with self.run_server() as c:
            c.register()
            project = c.project
        hour = (AT // 3600 - 20)*3600
        with sqlite3.connect(self.home/'traceway_telemetry.db') as db:
            for minute in [1,2]:
                db.execute("INSERT INTO metric_histograms(project_id,name,recorded_at,cnt,total,min_val,max_val,buckets,weight_squares) VALUES(?, 'delay', ?, 1, 1, 1, 1, ?, 1)",
                           (project,iso(hour+minute*60),'{"0":1}'))
        with self.run_server(SQLITE_RETENTION_DAYS='0'):
            for _ in range(50):
                with sqlite3.connect(self.home/'traceway_telemetry.db') as db:
                    rows = db.execute("SELECT grain_seconds,cnt,total,weight_squares,buckets FROM metric_histograms").fetchall()
                if len(rows)==1:
                    break
                time.sleep(.1)
            self.assertEqual(len(rows),1)
            self.assertEqual(rows[0][:4],(3600,2,2,2))
            self.assertEqual(json.loads(rows[0][4]),{'0':2})

    def test_cleanup(self):
        with self.run_server() as c:
            c.register()
            data = logs(5)
            rows = data['resourceLogs'][0]['scopeLogs'][0]['logRecords']
            rows[0]['timeUnixNano'] = str((AT - 86400*5)*10**9)
            rows[2]['timeUnixNano'] = rows[3]['timeUnixNano']
            c.call('POST','otel/v1/logs',data,token=c.ingest)
            token, project = c.token, c.project
        storage = self.home/'files'
        for name in ['recordings','synthetics','profiles','maps']:
            d = storage/name/'x'
            d.mkdir(parents=True)
            (d/'old').write_text('old')
            os.utime(d/'old',(AT-86400*3,)*2)
            (d/'fresh').write_text('fresh')
        for cap,n in [('0',4),('2',3)]:
            with self.run_server(SQLITE_RETENTION_DAYS='1',LOG_RECORDS_MAX_ROWS=cap,
                    STORAGE_PATH=str(storage),SESSION_RECORDING_RETENTION_DAYS='1',
                    SYNTHETICS_SCREENSHOT_RETENTION_DAYS='1',PROFILE_ARCHIVE_RAW='true',
                    PROFILE_RETENTION_DAYS='1') as c:
                c.token,c.project = token,project
                for _ in range(50):
                    res = c.call('POST','logs',dict(**PAGE,fromDate=iso(AT-86400*6),toDate=iso(AT+60)),scoped=True)
                    if len(res['data'])==n and len(list(storage.glob('*/x/old')))==1:
                        break
                    time.sleep(.1)
                self.assertEqual(len(res['data']),n)
                self.assertEqual(list(storage.glob('*/x/old')),[storage/'maps/x/old'])
                self.assertEqual(len(list(storage.glob('*/x/fresh'))),4)

    def test_retention_shrinks_the_file(self):
        with self.run_server() as c:
            c.register()
            project = c.project
        path = self.home/'traceway_telemetry.db'
        with contextlib.closing(sqlite3.connect(path)) as db, db:
            self.assertEqual(db.execute("PRAGMA auto_vacuum").fetchone(),(2,))
            db.executemany("INSERT INTO log_records(id,project_id,timestamp,body) VALUES(?,?,?,?)",
                ((str(uuid.uuid4()),project,iso(AT-86400*5),'x'*3500) for _ in range(6000)))
        full = path.stat().st_size
        self.assertGreater(full,20_000_000)
        with self.run_server(SQLITE_RETENTION_DAYS='1'):
            for _ in range(200):
                if path.stat().st_size < full/5:
                    break
                time.sleep(.1)
            self.assertLess(path.stat().st_size,full/5)

    def test_an_old_file_is_reported(self):
        with contextlib.closing(sqlite3.connect(self.home/'traceway_telemetry.db')) as db:
            db.execute("CREATE TABLE anything(id)")
        with self.run_server() as c:
            c.output.seek(0)
            text = c.output.read().decode()
        self.assertIn("was created without auto-vacuum",text)
        self.assertIn("sqlite#reclaiming-disk-space",text)


if __name__ == '__main__':
    unittest.main()
