"""MCP stdio and HTTP contracts. Tool calls use temporary local instances only."""
import json
import os
import sqlite3
import subprocess
import tempfile
import unittest
from contextlib import closing
from http.client import HTTPConnection
from server import REGISTRATION,fresh,logs,metrics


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

    def test_messages(self):
        """What the stdio server answers to each line, whichever client is on the other side."""
        def rpc(method,id=1,**more):
            return dict(jsonrpc="2.0",method=method,**({} if id is None else dict(id=id)),**more)
        def error(code,message,id=1,**data):
            return dict(jsonrpc="2.0",id=id,error=dict(code=code,message=message,**data))
        def ok(id=1,**result):
            return dict(jsonrpc="2.0",id=id,result=result)
        def refused(text):
            return ok(content=[dict(type="text",text="error=invalid_argument: "+text)],isError=True)
        def tool(name,arguments):
            return rpc("tools/call",params=dict(name=name,arguments=arguments))
        versions=["2025-11-25","2025-06-18","2025-03-26","2024-11-05"]
        later="2026-07-28"
        invalid,unknown,bad_params=-32600,-32601,-32602
        before=[
            (rpc("ping"),ok()),
            (rpc("tools/list"),error(invalid,'"tools/list" is invalid before the session is initialized')),
            (rpc("server/discover"),error(unknown,'method not found: "server/discover"')),
            (rpc("initialize",params=dict(protocolVersion=1)),error(bad_params,"invalid params: invalid type: integer `1`, expected a string")),
            (rpc("ping",params=dict(_meta={"io.modelcontextprotocol/protocolVersion":later})),
             error(-32022,f'protocol version "{later}" is not supported by this server',data=dict(supported=versions,requested=later))),
        ]
        after=[
            (rpc("notifications/initialized",id=None),None),
            (rpc("notifications/anything",id=None),None),
            (dict(jsonrpc="2.0",id=5,result={}),None),
            (rpc("ping",id="text"),ok(id="text")),
            (rpc("ping",id=7,params={}),ok(id=7)),
            (rpc("logging/setLevel",params=dict(level="info")),ok()),
            (rpc("initialize",params=init()),error(invalid,"the session is initialized already")),
            (rpc("nope"),error(unknown,'method not found: "nope"')),
            (rpc("completion/complete",params={}),error(unknown,'method not found: "completion/complete"')),
            (rpc("tools/call"),error(bad_params,"invalid params: missing field `name`")),
            (rpc("tools/list",params=dict(cursor="x")),error(bad_params,"invalid cursor: tools/list answers everything in one page")),
            (rpc("resources/read",params=dict(uri="nope")),error(bad_params,"resource not found",data=dict(uri="nope"))),
            (rpc("skills/get",params=dict(uri="nope")),error(bad_params,'no skill is served at "nope"')),
            (rpc("prompts/get",params=dict(name="nope")),error(bad_params,'unknown prompt "nope"')),
            (rpc("prompts/get",params=dict(name="debug_issue")),error(bad_params,'prompt "debug_issue" needs the argument "reference"')),
            (tool("nope",{}),error(bad_params,'unknown tool "nope"')),
            (tool("list_projects",[]),refused("arguments must be of type object, not []")),
            (tool("list_projects",dict(x=1)),refused("x is not an argument")),
            (tool("get_slo",{}),refused("id must be a positive integer")),
            (tool("get_slo",dict(id="x")),refused('id must be of type integer, not "x"')),
            (tool("query_metrics",dict(queries=[dict(name=1)])),refused("queries[0].name must be of type string, not 1")),
            (tool("query_logs",dict(since="1w")),None),
            ("not json",error(-32700,"expected ident at line 1 column 2",id=None)),
            ('{"jsonrpc":"2.0","id":1,',error(-32700,"EOF while parsing a value at line 1 column 24",id=None)),
            (dict(jsonrpc="1.0",id=1,method="ping"),error(invalid,"unknown variant `1.0`, expected `2.0`",id=None)),
            (dict(jsonrpc="2.0",id=True,method="ping"),error(invalid,"data did not match any variant of untagged enum Id",id=None)),
            ([],error(invalid,"empty batch",id=None)),
            ([rpc("ping")],error(invalid,"this revision of MCP has no batches",id=None)),
        ]
        url=f"http://127.0.0.1:{self.c.conn.port}"
        for key in ["CLI","WRITE_CLI"]:
            client=Stdio(os.environ[key],url,self.c.token,self.c.project)
            self.addCleanup(client.close)
            for message,expected in [*before,(rpc("initialize",params=init()),None),*after]:
                line=message if isinstance(message,str) else json.dumps(message)
                answers=isinstance(message,str) or isinstance(message,list) or "id" in message and "method" in message
                # The ping shows that a message without an answer got none.
                client.process.stdin.write(line+"\n"+("" if answers else json.dumps(rpc("ping",id="next"))+"\n"))
                client.process.stdin.flush()
                reply=json.loads(client.process.stdout.readline())
                with self.subTest(key=key,line=line[:200]):
                    if not answers:
                        self.assertEqual(reply,ok(id="next"))
                    elif expected:
                        self.assertEqual(reply,expected)
                    else:
                        self.assertIn("result",reply)

    def test_batches(self):
        """The revisions that had batches still take them."""
        client=Stdio(os.environ["CLI"],f"http://127.0.0.1:{self.c.conn.port}",self.c.token,self.c.project)
        self.addCleanup(client.close)
        hello=client.call("initialize",**dict(init(),protocolVersion="2025-03-26"))
        self.assertEqual(hello["protocolVersion"],"2025-03-26")
        batch=[dict(jsonrpc="2.0",method="notifications/initialized"),*[dict(jsonrpc="2.0",id=i,method="ping") for i in (1,2)]]
        print(json.dumps(batch),file=client.process.stdin,flush=True)
        self.assertEqual(json.loads(client.process.stdout.readline()),[dict(jsonrpc="2.0",id=i,result={}) for i in (1,2)])

    def test_mounts(self):
        """Every mount answers a GET before any session exists."""
        port = self.c.conn.port
        scope = (f'Bearer error="insufficient_scope", resource_metadata="http://127.0.0.1:{port}'
                 '/.well-known/oauth-protected-resource/mcp/write", scope="traceway:write"')
        for path in ["/mcp", "/mcp/", "/mcp/write", "/mcp/write/"]:
            write = path.startswith("/mcp/write")
            for accept, status, body in [(None, 403, "insufficient scope\n") if write else
                                         (None, 400, "Accept must contain 'text/event-stream' for GET requests\n"),
                                         ("text/event-stream", 403, "insufficient scope\n") if write else
                                         ("text/event-stream", 400, "Bad Request: GET requires an Mcp-Session-Id header\n")]:
                headers = {"Authorization": "Bearer "+self.c.token}
                if accept:
                    headers["Accept"] = accept
                self.c.conn.request("GET", path, headers=headers)
                r = self.c.conn.getresponse()
                with self.subTest(path=path, accept=accept):
                    self.assertEqual((r.status, r.read().decode()), (status, body))
                    self.assertEqual(r.getheader("Content-Type"), "text/plain; charset=utf-8")
                    self.assertEqual(r.getheader("WWW-Authenticate"), scope if write else None)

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


    def test_transport(self):
        """The streamable HTTP transport at /mcp and /mcp/write."""
        with closing(sqlite3.connect(self.c.directory/"traceway.db")) as db, db:
            user=db.execute("INSERT INTO users(name,email,password,created_at) SELECT 'Other','other@example.com',password,created_at FROM users").lastrowid
            db.execute("INSERT INTO organization_users(organization_id,user_id,role,created_at) VALUES(?,?,'user','2024-01-01T00:00:00Z')",(self.org,user))
        other=self.c.call("POST","login",dict(REGISTRATION,email="other@example.com"))["token"]
        self.c.call("PUT",f"organizations/{self.org}/agent-access",dict(agentWriteEnabled=True))
        writer=self.c.call("POST","personal-access-tokens",dict(name="w",scope="write",expiresInDays=5),status=201)["token"]
        held=[]

        def ask(method,body=None,path="/mcp",token=None,stream=False,**headers):
            conn=HTTPConnection("127.0.0.1",self.c.conn.port,timeout=10)
            h={"Authorization":"Bearer "+(token or self.c.token),"Accept":"application/json, text/event-stream","Content-Type":"application/json"}
            for k,v in headers.items():
                h[k.replace("_","-")]=v
            h={k:v for k,v in h.items() if v is not None}
            conn.request(method,path,json.dumps(body) if isinstance(body,(dict,list)) else body,h)
            res=conn.getresponse()
            if stream:
                held.append(conn)
                self.addCleanup(conn.close)
                text=res.read1(64).decode()
            else:
                text=res.read().decode()
                conn.close()
            return res,text

        def rpc(method,params=None,id=1):
            return dict(jsonrpc="2.0",method=method,**({} if id is None else dict(id=id)),**({} if params is None else dict(params=params)))

        sse={"Content-Type":"text/event-stream","Cache-Control":"no-cache","X-Accel-Buffering":"no"}
        plain={"Content-Type":"text/plain; charset=utf-8","Cache-Control":None,"X-Accel-Buffering":None}
        empty={"Content-Type":None,"Cache-Control":None}
        res,_=ask("POST",rpc("initialize",init()))
        sid=res.getheader("Mcp-Session-Id")
        self.assertTrue(sid)
        ask("POST",rpc("notifications/initialized",id=None),Mcp_Session_Id=sid)
        res,_=ask("POST",rpc("initialize",init()),path="/mcp/write",token=writer)
        written=res.getheader("Mcp-Session-Id")
        versions=["2025-11-25","2025-06-18","2025-03-26","2024-11-05"]
        unsupported=f"Bad Request: Unsupported protocol version (supported versions: {','.join(versions)})\n"
        def answer(id=1,**outcome):
            return "event: message\ndata: "+json.dumps(dict(jsonrpc="2.0",id=id,**outcome),separators=(",",":"))+"\n\n"
        def refusal(code,message,id=None,**data):
            return json.dumps(dict(jsonrpc="2.0",id=id,error=dict(code=code,message=message,**data)),separators=(",",":"))
        def version(v):
            return refusal(-32022,f'protocol version "{v}" is not supported by this server',1,data=dict(supported=versions,requested=v))
        pong=answer(result={})
        media="Content-Type must be 'application/json'\n"
        accept="Accept must contain both 'application/json' and 'text/event-stream'\n"
        as_json={"Content-Type":"application/json","Cache-Control":None}
        for name,request,status,text,headers in [
                ("content type",dict(Content_Type="text/plain"),415,media,plain),
                ("content type parameters",dict(Content_Type="Application/JSON; charset=utf-8"),200,pong,sse),
                ("accept",dict(Accept="application/json"),400,accept,plain),
                ("no accept",dict(Accept=None),400,accept,plain),
                ("wildcard accept",dict(Accept="*/*"),200,pong,sse),
                ("unknown session",dict(Mcp_Session_Id="nope"),404,"session not found\n",plain),
                ("write session on the read path",dict(Mcp_Session_Id=written,token=writer),404,"session not found\n",plain),
                ("session of another user",dict(token=other),403,"session user mismatch\n",plain),
                ("protocol version",dict(Mcp_Protocol_Version="1999-01-01"),400,version("1999-01-01"),as_json),
                ("protocol version without session",dict(Mcp_Protocol_Version="1999-01-01",Mcp_Session_Id=None,body=rpc("initialize",init())),400,version("1999-01-01"),as_json),
                ("later revision",dict(Mcp_Protocol_Version="2026-07-28"),400,version("2026-07-28"),as_json),
                ("later client looking for its server",dict(Mcp_Protocol_Version="2026-07-28",Mcp_Session_Id=None,body=rpc("server/discover",{})),200,
                 answer(error=dict(code=-32601,message='method not found: "server/discover"')),sse),
                ("empty body",dict(body=""),400,refusal(-32700,"EOF while parsing a value at line 1 column 0"),as_json),
                ("not json",dict(body="nope"),400,refusal(-32700,"expected ident at line 1 column 2"),as_json),
                ("not an object",dict(body="1"),400,refusal(-32600,"invalid type: integer `1`, expected struct Message"),as_json),
                ("version tag",dict(body=dict(jsonrpc="1.0",method="ping",id=1)),400,refusal(-32600,"unknown variant `1.0`, expected `2.0`"),as_json),
                ("nested 200 deep",dict(body="["*200+"]"*200),400,refusal(-32700,"recursion limit exceeded at line 1 column 128"),as_json),
                ("params type",dict(body=rpc("tools/list",dict(cursor=5))),200,
                 answer(error=dict(code=-32602,message="invalid params: invalid type: integer `5`, expected a string")),sse),
                ("response",dict(body=dict(jsonrpc="2.0",id=4,result={})),202,"",empty),
                ("notification",dict(body=rpc("notifications/initialized",id=None)),202,"",empty),
                ("unknown notification",dict(body=rpc("notifications/foo",id=None)),202,"",empty),
                ("empty batch",dict(body="[]"),400,refusal(-32600,"empty batch"),as_json),
                ("batch",dict(body=[rpc("ping",id=5),rpc("notifications/initialized",id=None),rpc("ping",id=6)]),200,answer(5,result={})+answer(6,result={}),sse),
                ("batch in 2025-06-18",dict(body=[rpc("ping")],Mcp_Protocol_Version="2025-06-18"),400,refusal(-32600,"revision 2025-06-18 of MCP has no batches",1),as_json),
                ("unknown method",dict(body=rpc("foo/bar",{})),200,answer(error=dict(code=-32601,message='method not found: "foo/bar"')),sse),
                ("missing params",dict(body=rpc("tools/call")),200,answer(error=dict(code=-32602,message="invalid params: missing field `name`")),sse),
                ("log level",dict(body=rpc("logging/setLevel",dict(level="info"))),200,pong,sse),
                ("unknown tool",dict(body=rpc("tools/call",dict(name="nope",arguments={}))),200,answer(error=dict(code=-32602,message='unknown tool "nope"')),sse),
                ("second initialize",dict(body=rpc("initialize",init())),200,answer(error=dict(code=-32600,message="the session is initialized already")),sse),
                ("request before initialize",dict(Mcp_Session_Id=None,body=rpc("tools/list",{})),200,
                 answer(error=dict(code=-32600,message='"tools/list" is invalid before the session is initialized')),sse),
                ("ping before initialize",dict(Mcp_Session_Id=None),200,pong,sse),
                ("notification before initialize",dict(Mcp_Session_Id=None,body=rpc("notifications/initialized",id=None)),202,"",empty),
                ("foreign host",dict(Host="example.com",Mcp_Session_Id=None,body=rpc("initialize",init())),403,"Forbidden: this Host does not name a local server\n",plain),
                ("GET accept",dict(method="GET",Accept="application/json"),400,"Accept must contain 'text/event-stream' for GET requests\n",plain),
                ("GET without session",dict(method="GET",Mcp_Session_Id=None),400,"Bad Request: GET requires an Mcp-Session-Id header\n",plain),
                ("GET unknown session",dict(method="GET",Mcp_Session_Id="nope"),404,"session not found\n",plain),
                ("GET another user",dict(method="GET",token=other),403,"session user mismatch\n",plain),
                ("GET protocol version",dict(method="GET",Mcp_Protocol_Version="1999-01-01"),400,unsupported,plain),
                ("GET replay",dict(method="GET",Last_Event_ID="abc_1"),400,"stream replay unsupported\n",plain),
                ("GET stream",dict(method="GET",stream=True),200,": ok\n\n",sse),
                ("second GET stream",dict(method="GET"),409,"this session has a stream already\n",plain),
                ("PUT",dict(method="PUT"),405,'{"error":"Method not allowed"}',{"Content-Type":"application/json","Allow":"GET,HEAD,POST,DELETE"}),
                ("DELETE without session",dict(method="DELETE",Mcp_Session_Id=None),400,"Bad Request: DELETE requires an Mcp-Session-Id header\n",plain),
                ("DELETE another user",dict(method="DELETE",token=other),403,"session user mismatch\n",plain),
                ("DELETE protocol version",dict(method="DELETE",Mcp_Protocol_Version="1999-01-01"),400,unsupported,plain),
                ("DELETE",dict(method="DELETE"),204,"",empty),
                ("DELETE again",dict(method="DELETE"),404,"session not found\n",plain),
                ("POST after DELETE",{},404,"session not found\n",plain)]:
            with self.subTest(name):
                request={"method":"POST","body":rpc("ping"),"Mcp_Session_Id":sid,**request}
                res,body=ask(request.pop("method"),request.pop("body"),**request)
                expected={"X-Content-Type-Options":"nosniff","Allow":None,"WWW-Authenticate":None,"Mcp-Session-Id":None,
                          "Access-Control-Allow-Origin":"*",**headers}
                self.assertEqual((res.status,body,{k:res.getheader(k) for k in expected}),(status,text,expected))
        for conn in held:
            conn.close()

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
