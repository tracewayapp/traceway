"""Check static assets, every CORS preflight, OAuth discovery and MCP path alias."""
from http.client import HTTPConnection
import json
import os
import time
import unittest

from frontend import BUNDLE
from mcp import init
from route_catalog import entries
from server import REGISTRATION, fresh


def record(method,path,status):
    if file:=os.getenv("TEST_EVIDENCE_FILE"):
        if path.startswith(("/_app/","/assets/")):
            path="/"+path.split("/")[1]+"/*filepath"
        with open(file,"a") as out:
            print(method,path,status,"origin.py",file=out)


class Origin(unittest.TestCase):
    def setUp(self):
        self.c=self.enterContext(fresh())

    def request(self,method,path,status=200,**kw):
        conn=self.c.conn
        conn.request(method,path,**kw)
        r=conn.getresponse()
        data=r.read()
        self.assertEqual(r.status,status,(method,path,data[:80]))
        self.assertEqual(r.getheader("X-Content-Type-Options"),"nosniff")
        self.assertEqual(r.getheader("Referrer-Policy"),"strict-origin-when-cross-origin")
        self.assertEqual(r.getheader("X-Frame-Options"),"DENY")
        self.assertEqual(r.getheader("Content-Security-Policy"),"frame-ancestors 'none'; base-uri 'self'; form-action 'self'")
        if status<400:
            record(method,path,status)
        return r.headers,data

    def test_preflight(self):
        for route,handler,_ in entries():
            if not route.startswith("OPTIONS "):
                continue
            with self.subTest(route=route):
                h,body=self.request(*route.split(),200,headers={"Origin":"https://example.test","Access-Control-Request-Method":"POST"})
                self.assertFalse(body)
                sdk=handler in ("CORSReport","OpampCors")
                def listed(name):
                    return {v.strip().lower() for v in (h[name] or "").split(",") if v.strip()}
                methods={"WellKnownCors":{"get"},"MCPCors":{"get","post","delete"}}
                self.assertEqual(h["Access-Control-Allow-Origin"],"*")
                self.assertEqual(listed("Access-Control-Allow-Methods"),methods.get(handler,{"post"}))
                self.assertEqual(h["Access-Control-Max-Age"],"7200" if sdk else "600")
                headers={"authorization","content-type","accept","mcp-session-id","mcp-protocol-version","last-event-id"}
                if sdk:
                    headers={"content-type","content-encoding","authorization"}
                if handler=="OpampCors":
                    headers.add("opamp-instance-uid")
                self.assertEqual(listed("Access-Control-Allow-Headers"),headers)
        # What a page may read of the answer itself.
        for path,exposed in [("/api/report","retry-after"),("/mcp","mcp-session-id,www-authenticate")]:
            h,_=self.request("POST",path,401,headers={"Origin":"https://example.test"},body="{}")
            self.assertEqual(h["Access-Control-Expose-Headers"].replace(" ","").lower(),exposed)
        self.request("OPTIONS","/api/projects",405)

    def test_assets(self):
        for name in ("_app/version.json","favicon.ico","robots.txt"):
            data=(BUNDLE/name).read_bytes()
            self.assertEqual(self.request("GET","/"+name)[1],data)
        self.assertEqual(self.request("HEAD","/_app/version.json")[1],b"")
        for method in ("GET","HEAD"):
            self.request(method,"/assets/absent.js")
        self.c=self.enterContext(fresh(API_ONLY="true"))
        for path in ("/","/account","/_app/version.json","/favicon.ico"):
            self.assertEqual(json.loads(self.request("GET",path,404)[1]),{"error":"Not found"})
        record("*","NoRoute",404)
        self.assertEqual(self.request("GET","/health")[1],b"OK")
        self.assertEqual(json.loads(self.request("GET","/version")[1]),{"version":"0.0.1"})

    def test_discovery(self):
        url=f"http://127.0.0.1:{self.c.conn.port}"
        for suffix in ("","/mcp","/mcp/write"):
            res=json.loads(self.request("GET","/.well-known/oauth-protected-resource"+suffix)[1])
            self.assertEqual(res["resource"],url+suffix)
            self.assertEqual(res["authorization_servers"],[url])
        res=json.loads(self.request("GET","/.well-known/oauth-authorization-server")[1])
        self.assertEqual(res["issuer"],url)
        self.assertEqual(res["token_endpoint"],url+"/api/auth/token")

    def test_mcp_aliases(self):
        self.c.register()
        write=self.c.call("POST","personal-access-tokens",dict(name="agent",scope="write",expiresInDays=1),status=201)["token"]
        for path in ("/mcp","/mcp/","/mcp/write","/mcp/write/"):
            with self.subTest(path=path):
                token=write if "write" in path else self.c.token
                h={"Authorization":"Bearer "+token,"Content-Type":"application/json","Accept":"application/json, text/event-stream"}
                body=json.dumps(dict(jsonrpc="2.0",method="initialize",params=init(),id=1))
                headers,data=self.request("POST",path,headers=h,body=body)
                self.assertIn(b"protocolVersion",data)
                sid=headers["Mcp-Session-Id"]
                self.assertTrue(sid)
                h["Mcp-Session-Id"]=sid
                stream=HTTPConnection("127.0.0.1",self.c.conn.port,timeout=4)
                try:
                    stream.request("GET",path,headers=h)
                    res=stream.getresponse()
                    self.assertEqual(res.status,200)
                    self.assertIn("text/event-stream",res.getheader("Content-Type",""))
                    record("GET",path,res.status)
                    self.request("DELETE",path,204,headers=h)
                    res.close()
                finally:
                    stream.close()
                self.request("POST",path,404,headers=h,body=json.dumps(dict(jsonrpc="2.0",method="tools/list",params={},id=2)))


class Unconfigured(unittest.TestCase):
    """Without APP_BASE_URL the address is the one the request came in on, as the Docker images start."""
    def read(self,c,method,path,host,body=None,**headers):
        c.conn.putrequest(method,path,skip_host=True)
        c.conn.putheader("Host",host)
        for name,value in {"Content-Type":"application/json",**headers}.items():
            c.conn.putheader(name.replace("_","-"),value)
        data=json.dumps(body).encode() if body is not None else b""
        c.conn.putheader("Content-Length",str(len(data)))
        c.conn.endheaders(data)
        r=c.conn.getresponse()
        raw=r.read()
        return r,json.loads(raw) if raw[:1] in b"[{" else raw

    def test_addresses(self):
        with fresh(APP_BASE_URL=None) as c:
            c.register()
            auth=dict(Authorization="Bearer "+c.token)
            for host,headers,base in [
                    ("10.0.0.5:8082",{},"http://10.0.0.5:8082"),
                    ("backend",dict(X_Forwarded_Host="traceway.example, inner",X_Forwarded_Proto="https,http"),"https://traceway.example"),
                    ("traceway.example",dict(X_Forwarded_Proto="https"),"https://traceway.example")]:
                with self.subTest(base=base):
                    _,doc=self.read(c,"GET","/.well-known/oauth-authorization-server",host,**headers)
                    self.assertEqual(doc["issuer"],base)
                    self.assertEqual(doc["token_endpoint"],base+"/api/auth/token")
                    _,doc=self.read(c,"GET","/.well-known/oauth-protected-resource/mcp",host,**headers)
                    self.assertTrue(doc["resource"].startswith(base),doc)
                    r,_=self.read(c,"POST","/mcp",host,init(),**headers)
                    self.assertEqual(r.status,401)
                    self.assertIn(f'resource_metadata="{base}/.well-known/',r.getheader("WWW-Authenticate"))
                    _,doc=self.read(c,"POST","/api/auth/device/authorize",host,dict(client_id="traceway-cli"),**headers)
                    self.assertEqual(doc["verification_uri"],base+"/device")
                    _,doc=self.read(c,"GET","/api/projects",host,**headers,**auth)
                    self.assertEqual(doc[0]["backendUrl"],base)

    def test_mail_never_takes_the_address_from_a_request(self):
        with fresh(APP_BASE_URL=None) as c:
            c.register()
            r,_=self.read(c,"POST","/api/forgot-password","attacker.example",dict(email=REGISTRATION["email"]))
            self.assertEqual(r.status,200)
            for _ in range(50):
                c.output.seek(0)
                text=c.output.read().decode()
                if "http://localhost:5173/" in text or "attacker.example" in text:
                    break
                time.sleep(.1)
            self.assertIn("http://localhost:5173/",text)
            self.assertNotIn("attacker.example",text)


if __name__=="__main__":
    unittest.main()
