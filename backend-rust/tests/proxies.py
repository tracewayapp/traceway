"""Client address selection for session records behind proxies."""
from contextlib import closing
import json
import sqlite3
import unittest
import uuid
from server import AT, fresh, iso


class Proxies(unittest.TestCase):
    def test_select(self):
        for config,cases in [
            ({},[('198.51.100.7, 192.0.2.3','192.0.2.3'),('2001:db8::1, ::1','2001:db8::1'),
                 ('invalid','198.51.100.1')]),
            (dict(TRUSTED_PROXIES='192.0.2.0/24'),[('198.51.100.7','127.0.0.1')]),
            (dict(TRUSTED_PROXIES='127.0.0.1, 192.0.2.0/24, '),[('198.51.100.7, 192.0.2.3','198.51.100.7')]),
            (dict(TRUSTED_PROXIES='*'),[('198.51.100.7, 192.0.2.3','198.51.100.7')]),
            (dict(TRUSTED_PROXIES='192.0.2.0/24',TRUSTED_PROXY_HEADER='X-Edge-Address'),
             [('198.51.100.7','203.0.113.1')])]:
            with self.subTest(config=config),fresh(**config) as c:
                c.register()
                for chain,ip in cases:
                    sid=str(uuid.uuid4())
                    data=dict(collectionFrames=[dict(sessions=[dict(id=sid,startedAt=iso(AT),clientIP='192.0.2.10')])])
                    c.call('POST','report',data,token=c.ingest,headers={
                        'X-Forwarded-For':chain,'X-Real-IP':'198.51.100.1','X-Edge-Address':'203.0.113.1'})
                    with closing(sqlite3.connect(c.directory/'traceway_telemetry.db')) as db:
                        client,attrs=db.execute("select client_ip,attributes from sessions where id=?",(sid,)).fetchone()
                    self.assertEqual((client,json.loads(attrs)['client.ip']),(ip,ip))

    def test_a_line_per_proxy(self):
        """HAProxy adds a line of its own, so the address the client wrote itself must not win."""
        with fresh(TRUSTED_PROXIES='127.0.0.1') as c:
            c.register()
            sid=str(uuid.uuid4())
            body=json.dumps(dict(collectionFrames=[dict(sessions=[dict(id=sid,startedAt=iso(AT))])])).encode()
            c.conn.putrequest('POST','/api/report')
            for name,value in [('Authorization','Bearer '+c.ingest),('Content-Type','application/json'),
                               ('Content-Length',str(len(body))),('X-Forwarded-For','1.1.1.1'),
                               ('X-Forwarded-For','203.0.113.9')]:
                c.conn.putheader(name,value)
            c.conn.endheaders(body)
            r=c.conn.getresponse()
            r.read()
            self.assertEqual(r.status,200)
            with closing(sqlite3.connect(c.directory/'traceway_telemetry.db')) as db:
                self.assertEqual(db.execute("select client_ip from sessions where id=?",(sid,)).fetchone(),('203.0.113.9',))

    def test_config(self):
        with self.assertRaises(RuntimeError):
            with fresh(TRUSTED_PROXIES='127.0.0.1/44'):
                self.fail('accepted invalid CIDR')


if __name__=='__main__':
    unittest.main()
