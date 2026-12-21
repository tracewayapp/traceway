"""Fixed-window throttles and body guards, using disposable loopback listeners."""
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
from http.client import HTTPConnection
import json
import unittest

from server import fresh


class Limits(unittest.TestCase):
    def setUp(self):
        self.c=self.enterContext(fresh(REPORT_MAX_BODY_MB='1'))
        self.org=self.c.register()['organizations'][0]['id']

    def request(self,method,path,body=b'{}',ingest=False,partial=False):
        with closing(HTTPConnection("127.0.0.1",self.c.conn.port,timeout=43)) as conn:
            headers={'Content-Type':'application/json','Authorization':'Bearer '+(self.c.ingest if ingest else self.c.token)}
            if partial:
                headers['Content-Length']=str(len(body)+100)
            conn.request(method,'/api/'+path,body,headers)
            r=conn.getresponse()
            raw=r.read()
            return r.status,r.getheader('Retry-After'),raw

    def test_unread_body(self):
        """An answer sent before the body is read keeps the connection open, up to 256 KB left unread."""
        with closing(HTTPConnection("127.0.0.1",self.c.conn.port,timeout=10)) as conn:
            for body,status in [(b'{"a":1}',401),(b'x'*(200<<10),404),(b'{}',401)]:
                conn.request("POST","/api/"+("nothing" if status==404 else "projects"),body,
                             {'Content-Type':'application/json','Authorization':'Bearer '+(self.c.token if status==404 else 'bad')})
                r=conn.getresponse()
                r.read()
                self.assertEqual(r.status,status)
                self.assertFalse(r.will_close)

    def test_slow(self):
        def probe(path):
            with self.subTest(path=path):
                ingest=path!='login'
                code,hint,body=self.request("POST",path,b'{',ingest,True)
                self.assertEqual(code,503 if ingest else 408,body)
                self.assertEqual(hint,'2' if ingest else None)
                self.assertEqual(json.loads(body),{'error':'Request body arrived too slowly'})
        with ThreadPoolExecutor(3) as pool:
            list(pool.map(probe,['login','report','otel/v1/logs']))

    def test_cap(self):
        code,_,body=self.request("POST","login",b' '*65537)
        self.assertEqual(code,413)
        self.assertEqual(json.loads(body),{'error':'Request body too large'})
        code,_,body=self.request("POST","report",b'{"padding":"'+b'a'*(1536<<10)+b'"}',True)
        self.assertEqual(code,200)
        self.assertEqual(json.loads(body),{'discarded':'body_too_large'})

    def test_throttle(self):
        for method,path,n,seconds,data in [
            ('POST','auth/logout',20,60,b'{}'),
            ('POST','ack/invalid',10,60,b'{}'),
            ('GET','ack/invalid',30,60,b''),
            ('POST','setup-tokens',10,3600,json.dumps({'organizationId':self.org}).encode()),
            ('GET','setup/drafts',60,60,b'')]:
            with self.subTest(method=method,path=path):
                for _ in range(n):
                    self.assertNotEqual(self.request(method,path,data)[0],429)
                code,hint,body=self.request(method,path,data)
                self.assertEqual(code,429)
                self.assertTrue(seconds-5<=int(hint)<=seconds,hint)
                self.assertEqual(json.loads(body),{'error':f'Too many requests, try again in {hint}s'})


if __name__=='__main__':
    unittest.main()
