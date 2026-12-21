import gzip
import os
from pathlib import Path
import tempfile
import unittest

from server import fresh,serve

BUNDLE=Path(__file__).resolve().parents[2]/"backend/static/frontend"


class Frontend(unittest.TestCase):
    def setUp(self):
        self.c=self.enterContext(fresh())

    def request(self,path,code=200,**headers):
        conn=self.c.conn
        conn.request("GET",path,headers=headers)
        res=conn.getresponse()
        data=res.read()
        self.assertEqual(res.status,code,(path,data[:80]))
        return res.headers,data

    def test_assets(self):
        shell=(BUNDLE/'index.html').read_bytes()
        for path in ["/","/account","/issues/abcd"]:
            h,content=self.request(path)
            self.assertEqual(h["X-Frame-Options"],"DENY")
            self.assertEqual(content,shell)
        self.request("/account",404,Accept="application/json")
        self.request("/api/missing",404)
        self.request("/_app/nonexistent.js",404)
        h,body=self.request("/embed/dashboard")
        self.assertNotIn("X-Frame-Options",h)
        self.assertEqual(body,(BUNDLE/'embed/dashboard.html').read_bytes())
        h,body=self.request("/_app/version.json")
        self.assertEqual(h["Cache-Control"],"no-cache")
        self.assertEqual(body,(BUNDLE/'_app/version.json').read_bytes())
        script=max((BUNDLE/'_app/immutable').rglob("*.js"),key=lambda p:p.stat().st_size)
        h,body=self.request('/'+str(script.relative_to(BUNDLE)),**{'Accept-Encoding':'gzip'})
        self.assertEqual(h['Cache-Control'],'public, max-age=31536000, immutable')
        self.assertEqual(h['Content-Encoding'],'gzip')
        self.assertEqual(gzip.decompress(body),script.read_bytes())

    def test_origin(self):
        self.assertEqual(self.request('/health')[1],b'OK')
        self.assertEqual(self.request('/version')[1],b'{"version":"0.0.1"}')
        for path,methods in [('/api/auth/token','POST, OPTIONS'),('/api/oauth/register','POST, OPTIONS'),
                             ('/mcp','GET, POST, DELETE, OPTIONS'),('/.well-known/oauth-authorization-server','GET, OPTIONS')]:
            self.c.conn.request('OPTIONS',path,headers={'Origin':'https://example.test'})
            response=self.c.conn.getresponse()
            self.assertEqual(response.read(),b'')
            self.assertEqual(response.status,204)
            self.assertEqual(response.headers['Access-Control-Allow-Origin'],'*')
            self.assertEqual(response.headers['Access-Control-Allow-Methods'],methods)
        self.c.call('POST','has-organizations',status=404)
        h,body=self.request('/api/projects/?a=1',301)
        self.assertEqual(h['Location'],'/api/projects?a=1')
        self.assertEqual(h['Content-Type'],'text/html; charset=utf-8')
        self.assertEqual(body,b'<a href="/api/projects?a=1">Moved Permanently</a>.\n\n')
        h,body=self.request('/api/projects/',301,**{'X-Forwarded-Prefix':'/pre fix//x'})
        self.assertEqual((h['Location'],body),('/prefix/x/api/projects',b'<a href="/prefix/x/api/projects">Moved Permanently</a>.\n\n'))
        self.assertEqual(self.request('/api/projects/',301,**{'X-Forwarded-Prefix':'/'})[0]['Location'],'/api/projects')

    def test_domain(self):
        c=self.c
        org=c.register()["organizations"][0]["id"]
        check=c.call("POST","synthetics/checks",dict(name="Shop",checkType="http",intervalSeconds=3600,
            timeoutSeconds=3,enabled=False,failureThreshold=2,config=dict(url="https://example.invalid")),scoped=True,status=201)
        domain='uptime.example.org'
        c.call("POST",f"organizations/{org}/status-pages",dict(name="Shop & Co",slug="service",isPublic=True,
            checkIds=[check["id"]],description="Check <all>",customDomain=domain),status=201)
        h,body=self.request("/",Host=domain+":443")
        self.assertNotIn("X-Frame-Options",h)
        self.assertIn(b'<title>Shop &amp; Co status</title>',body)
        self.assertIn(b'content="Check &lt;all&gt;"',body)
        self.assertIn(b'<meta name="traceway-status-slug" content="service">',body)
        h,body=self.request('/login',302,Host=domain)
        self.assertEqual(h['Location'],'/')
        self.assertEqual((h['Content-Type'],body),('text/html; charset=utf-8',b'<a href="/">Found</a>.\n\n'))
        self.assertNotIn(b'traceway-status-slug',self.request('/')[1])


class Environment(unittest.TestCase):
    def test_load(self):
        path=Path(self.enterContext(tempfile.TemporaryDirectory()))
        (path/'.env').write_text('PORTS=0\nJWT_SECRET=short\nexport SQLITE_PATH="local file.db"\n')
        with serve(os.environ['SERVER'],path,'k'*42,settings={'SQLITE_PATH':None}) as c:
            c.register()
            self.assertTrue((path/'local file.db').exists())


if __name__=="__main__":
    unittest.main()
