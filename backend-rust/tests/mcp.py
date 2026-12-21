"""MCP stdio and HTTP contracts. Tool calls use temporary local instances only."""
import json
import os
import subprocess
import tempfile
import unittest
from server import fresh,logs,metrics


def init():
    return dict(protocolVersion="2025-11-25",capabilities={"extensions":{"io.modelcontextprotocol/skills":{}}},
                clientInfo=dict(name="contract",version="1"))


class Stdio:
    def __init__(self,binary,url,token,project):
        self.home=tempfile.TemporaryDirectory()
        self.process=subprocess.Popen([binary,"mcp"],stdin=subprocess.PIPE,stdout=subprocess.PIPE,text=True,
                env=dict(PATH=os.environ["PATH"],HOME=self.home.name,TRACEWAY_URL=url,TRACEWAY_TOKEN=token,TRACEWAY_PROJECT=project))
        self.seq=0

    def close(self):
        self.process.stdin.close()
        self.process.wait(timeout=5)
        self.process.stdout.close()
        self.home.cleanup()

    def call(self,method,**params):
        self.seq+=1
        msg=dict(jsonrpc="2.0",method=method,params=params)
        if not method.startswith("notifications/"):
            msg["id"]=self.seq
        print(json.dumps(msg),file=self.process.stdin,flush=True)
        if "id" not in msg:
            return
        response=json.loads(self.process.stdout.readline())
        assert response["id"]==self.seq
        return response.get("result",response)


class Mcp(unittest.TestCase):
    def setUp(self):
        self.c=self.enterContext(fresh())
        self.org=self.c.register()["organizations"][0]["id"]
        self.c.call("POST","otel/v1/metrics",metrics(),token=self.c.ingest)
        self.c.call("POST","otel/v1/logs",logs(1),token=self.c.ingest)

    def test_stdio(self):
        for write in [False,True]:
            url=f"http://127.0.0.1:{self.c.conn.port}"
            rpc=Stdio(os.environ["WRITE_CLI" if write else "CLI"],url,self.c.token,self.c.project)
            self.addCleanup(rpc.close)
            f=rpc.call
            hello=f("initialize",**init())
            self.assertIn(url,hello["instructions"])
            self.assertEqual(hello["serverInfo"],dict(name="traceway",title="Traceway",version="dev"))
            f("notifications/initialized")
            tools={t["name"] for t in f("tools/list")["tools"]}
            self.assertEqual(len(tools),100 if write else 46)
            self.assertEqual("create_team" in tools,write)
            skills=f("skills/list")["skills"]
            self.assertEqual(len(skills),4 if write else 3)
            for skill in skills:
                self.assertEqual(f("skills/get",uri=skill["uri"])["skill"],skill)
                self.assertGreater(len(f("resources/read",uri=skill["uri"])["contents"][0]["text"]),100)
            self.assertIn("Sample issue",str(f("prompts/get",name="debug_issue",arguments=dict(reference="Sample issue"))))
            def tool(name,**args):
                reply=f("tools/call",name=name,arguments=args)
                self.assertFalse(reply.get("isError"),reply)
                return reply["structuredContent"]
            self.assertEqual(tool("list_projects"),dict(defaultProjectId=self.c.project,projects=[dict(id=self.c.project,name="Orders")]))
            self.assertEqual(tool("query_logs")["data"][0]["body"],"Order 0")
            self.assertEqual(tool("query_metrics",queries=[dict(name="temp",aggregation="avg")])["results"][0]["unit"],"C")
            self.assertEqual(tool("list_pages")["pagination"]["pageSize"],20)
            self.assertEqual(tool("list_checks"),dict(checks=[]))
            self.assertEqual(tool("list_organization_members",organization_id=self.org)["data"][0]["name"],"Owner")
            if write:
                team=tool("create_team",organization_id=self.org,data=dict(name="Dispatch"))
                self.assertEqual(tool("list_teams",organization_id=self.org)["teams"][0]["name"],team["name"])
            else:
                self.assertEqual(f("tools/call",name="create_team",arguments={})["error"]["code"],-32602)

    def test_http(self):
        def send(method,params,session=None,path="/mcp",token=None,status=200):
            headers={"Authorization":"Bearer "+(token or self.c.token),"Accept":"application/json, text/event-stream","Content-Type":"application/json"}
            if session:
                headers["Mcp-Session-Id"]=session
            body=json.dumps(dict(jsonrpc="2.0",method=method,id=1,params=params))
            self.c.conn.request("POST",path,body,headers)
            res=self.c.conn.getresponse()
            raw=res.read().decode()
            self.assertEqual(res.status,status,raw[:200])
            if status!=200:
                return
            if "text/event-stream" in res.getheader("Content-Type",""):
                raw=next(s[5:] for s in raw.splitlines() if s.startswith("data:"))
            return res.getheader("Mcp-Session-Id"),json.loads(raw)["result"]
        send("initialize",init(),token="bad",status=401)
        send("initialize",init(),path="/mcp/write",status=403)
        sid,hello=send("initialize",init())
        self.assertTrue(sid)
        self.assertEqual(hello["serverInfo"],dict(name="traceway",title="Traceway",version="0.0.1"))
        self.assertEqual(len(send("tools/list",{},sid)[1]["tools"]),46)
        result=send("tools/call",dict(name="list_projects",arguments={}),sid)[1]
        self.assertEqual(result["structuredContent"]["projects"][0]["name"],"Orders")
        self.c.conn.request("DELETE","/mcp",headers={"Mcp-Session-Id":sid,"Authorization":"Bearer "+self.c.token})
        res=self.c.conn.getresponse()
        res.read()
        self.assertIn(res.status,[200,204])
        send("tools/list",{},sid,status=404)


    def test_challenge(self):
        base=f"http://127.0.0.1:{self.c.conn.port}/.well-known/oauth-protected-resource"
        write=', scope="traceway:write"'
        for path,credential,status,text,challenge in [
                ("/mcp/write","Bearer "+self.c.token,403,"insufficient scope",f'error="insufficient_scope", resource_metadata="{base}/mcp/write"'+write),
                ("/mcp","Bearer bad",401,"invalid token",f'error="invalid_token", resource_metadata="{base}/mcp"'),
                ("/mcp/write","bearer  bad",401,"invalid token",f'error="invalid_token", resource_metadata="{base}/mcp/write"'+write),
                ("/mcp",None,401,"no bearer token",f'resource_metadata="{base}/mcp"'),
                ("/mcp/write",self.c.token,401,"no bearer token",f'resource_metadata="{base}/mcp/write"'+write),
                ("/mcp","Bearer a b",401,"no bearer token",f'resource_metadata="{base}/mcp"')]:
            with self.subTest(path=path,credential=credential):
                headers={"Accept":"application/json, text/event-stream","Content-Type":"application/json"}
                if credential:
                    headers["Authorization"]=credential
                self.c.conn.request("POST",path,json.dumps(dict(jsonrpc="2.0",method="initialize",id=1,params=init())),headers)
                res=self.c.conn.getresponse()
                self.assertEqual((res.status,res.read().decode(),res.getheader("Content-Type"),res.getheader("WWW-Authenticate")),
                                 (status,text+"\n","text/plain; charset=utf-8","Bearer "+challenge))


if __name__=="__main__":
    unittest.main()
