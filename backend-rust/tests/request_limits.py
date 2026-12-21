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

    def test_head_limits(self):
        """A request head of up to 1 MB and 4 KB is read, long request target included; a longer one
        gets net/http's 431 text and the connection closes. So does a head of more than 500 fields;
        a target past 64 KB is read whole."""
        import socket
        def send(head):
            with socket.create_connection(("127.0.0.1", self.c.conn.port), timeout=20) as s:
                try:
                    s.sendall(head)
                except OSError:
                    pass
                data = b""
                while not data.endswith((b"}", b"Too Large")):
                    chunk = s.recv(65536)
                    if not chunk:
                        break
                    data += chunk
                status = data.split(b"\r\n")[0].decode()
                return status, data.partition(b"\r\n\r\n")[2], b"onnection: close" in data.partition(b"\r\n\r\n")[0]
        ok = "HTTP/1.1 200 OK"
        big = "HTTP/1.1 431 Request Header Fields Too Large"
        line = lambda target: b"GET /api/has-organizations" + target + b" HTTP/1.1\r\nHost: x\r\n"
        for head, status in [(line(b"") + b"X-Big: " + b"a" * 1_040_000 + b"\r\n\r\n", ok),
                             (line(b"?x=" + b"a" * 1_040_000) + b"\r\n", ok),
                             (line(b"?x=" + b"a" * 70_000) + b"\r\n", ok),
                             (line(b"") + b"X-Big: " + b"a" * 1_100_000 + b"\r\n\r\n", big),
                             (line(b"?x=" + b"a" * 1_100_000) + b"\r\n", big),
                             (line(b"") + b"".join(b"X-H%d: v\r\n" % i for i in range(150)) + b"\r\n", ok),
                             (line(b"") + b"".join(b"X-H%d: v\r\n" % i for i in range(600)) + b"\r\n", big),
                             (line(b"") + b"X-H: v\r\n" * 1200 + b"\r\n", big)]:
            got, body, closed = send(head)
            self.assertEqual(got, status, len(head))
            if status == big:
                self.assertEqual(body, b"431 Request Header Fields Too Large")
                self.assertTrue(closed)
        late = "/api/prometheus/%s/api/v1/query?pad=%s&query=vector(7)&time=1700000000" % (self.c.project, "a" * 100_000)
        got, body, _ = send(("GET %s HTTP/1.1\r\nHost: x\r\nAuthorization: Bearer %s\r\n\r\n" % (late, self.c.token)).encode())
        self.assertEqual(got, ok)
        self.assertEqual(json.loads(body)["data"]["result"][0]["value"][1], "7")
        self.assertEqual(send(line(b"/" + b"a" * 70_000) + b"\r\n")[0], "HTTP/1.1 404 Not Found")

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
