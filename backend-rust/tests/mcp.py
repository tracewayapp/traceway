"""MCP stdio and HTTP contracts. Tool calls use temporary local instances only."""
import json
import os
import select
import socket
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

    def wire(self,binary,url,lines):
        """Send each line to a fresh stdio server and keep the bytes it answers before the next one."""
        home=self.enterContext(tempfile.TemporaryDirectory())
        p=subprocess.Popen([binary,"mcp"],stdin=subprocess.PIPE,stdout=subprocess.PIPE,stderr=subprocess.PIPE,
                env=dict(PATH=os.environ["PATH"],HOME=home,TRACEWAY_URL=url,TRACEWAY_TOKEN=self.c.token,TRACEWAY_PROJECT=self.c.project))
        fd,answers=p.stdout.fileno(),[]
        for line in lines:
            try:
                msg=json.loads(line)
            except ValueError:
                msg=None
            calls=[m for m in (msg if isinstance(msg,list) else [msg]) if isinstance(m,dict) and m.get("id") is not None and "method" in m]
            done=(lambda b:b.rstrip().endswith(b"]")) if isinstance(msg,list) and calls else \
                (lambda b,i=json.dumps(calls[0]["id"]).encode():(b'"id":%s,"result"'%i in b or b'"id":%s,"error"'%i in b) and b.endswith(b"\n")) if calls else None
            try:
                p.stdin.write(line.encode()+b"\n")
                p.stdin.flush()
            except BrokenPipeError:
                break
            got=b""
            while select.select([fd],[],[],10 if done else 0.3)[0]:
                chunk=os.read(fd,1<<20)
                got+=chunk
                if not chunk or done and done(got):
                    break
            answers.append((line[:120],got.decode()))
        try:
            p.stdin.close()
        except BrokenPipeError:
            pass
        answers.append(("end",p.stdout.read().decode(),p.wait(10),p.stderr.read().decode()))
        p.stdout.close()
        p.stderr.close()
        return answers

    def test_wire(self):
        """Every JSON-RPC method's answers and failures, byte for byte as Go's stdio server writes them."""
        url=f"http://127.0.0.1:{self.c.conn.port}"
        with socket.socket() as sock:
            sock.bind(("127.0.0.1",0))
            closed=f"http://127.0.0.1:{sock.getsockname()[1]}"
        def rpc(i,method,params=None,raw=None):
            msg='{"jsonrpc":"2.0","id":%s,"method":"%s"'%(json.dumps(i),method)
            if raw is not None:
                msg+=',"params":'+raw
            elif params is not None:
                msg+=',"params":'+json.dumps(params,separators=(",",":"))
            return msg+"}"
        def start(version="2025-11-25"):
            return [rpc(0,"initialize",dict(init(),protocolVersion=version)),'{"jsonrpc":"2.0","method":"notifications/initialized"}']
        bad=["null","[]","1",'"x"',"{}",'{"cursor":1}','{"_meta":1}','{"name":1}','{"uri":1}','{"level":1}','{"cursor":"x"}',
             '{"name":"list_projects","arguments":"x"}','{"cursor":1,"_meta":2}']
        methods=["ping","tools/list","prompts/list","resources/list","resources/templates/list","skills/list","skills/get",
                 "tools/call","prompts/get","resources/read","logging/setLevel","completion/complete","resources/subscribe",
                 "resources/unsubscribe","server/discover","subscriptions/listen","notifications/initialized",
                 "notifications/cancelled","roots/list","nope"]
        matrix=start()+[rpc(i,m,raw=p) for i,(m,p) in enumerate(((m,p) for m in methods for p in [None,*bad]),10)]
        deep="["*150+"]"*150
        calls=start()+[rpc(i,m,p) for i,(m,p) in enumerate([
            ("tools/call",dict(name="list_projects",arguments={})),("tools/call",dict(name="list_slos")),
            ("tools/call",dict(name="list_projects",arguments={"x":1})),("tools/call",dict(name="get_slo",arguments={})),
            ("tools/call",dict(name="get_slo",arguments=dict(id="x"))),("tools/call",dict(name="get_slo",arguments=dict(id=999))),
            ("tools/call",dict(name="list_slos",arguments=dict(project_id=1))),("tools/call",dict(name="nope",arguments={})),
            ("tools/call",dict(name="list_projects",arguments=[])),("tools/call",dict(name="list_projects",arguments=True)),
            ("tools/call",dict(name="list_projects",arguments=json.loads(deep))),
            ("tools/call",dict(name="list_slos",arguments=dict(project_id=json.loads(deep)))),
            ("tools/call",dict(name="query_logs",arguments=dict(since="1w"))),("tools/call",dict(name="query_logs",arguments={})),
            *[("tools/call",dict(name="query_logs",arguments=a)) for a in [dict(since="7d2h"),dict(since="0d"),dict(since="1.5d"),
              dict(since="-1h"),dict(since="1h30m"),dict(since="x"),dict(since="1"),dict(since=".h"),dict(since="1µs"),
              dict(since="99999999999999999999h"),{"from":"x","to":"y"},{"from":"2026-01-01T00:00:00Z"},
              {"from":"2026-01-02T00:00:00Z","to":"2026-01-01T00:00:00Z"},{"since":"1h","from":"2026-01-01T00:00:00Z"},
              {"from":"2026-13-01T00:00:00Z","to":"2026-01-01T00:00:00Z"},{"from":"2026-01-01t00:00:00z","to":"2026-01-01T00:00:00Z"}]],
            ("tools/call",dict(name="list_exceptions",arguments=dict(page_size=0))),
            ("tools/call",dict(name="query_metrics",arguments=dict(queries=[dict(name=1)]))),
            ("tools/call",dict(name="query_metrics",arguments=dict(queries="x"))),("tools/call",dict(name="list_projects",arguments=None)),
            ("prompts/get",dict(name="debug_issue",arguments=dict(reference="<a&b> \u2028\"x"))),
            ("prompts/get",dict(name="debug_issue",arguments=dict(reference=None))),("prompts/get",dict(name="debug_issue")),
            ("prompts/get",dict(name="whats_broken",arguments=dict(window=""))),("prompts/get",dict(name="nope")),
            ("skills/get",dict(uri="skill://traceway/SKILL.md")),("skills/get",dict(uri="nope")),("skills/get",dict(uri="")),
            ("resources/read",dict(uri="traceway://knowledge/debug-flow")),("resources/read",dict(uri="<nope>")),
            ("completion/complete",dict(ref=1)),("completion/complete",dict(ref=dict(type=1))),("completion/complete",dict(ref={})),
            ("completion/complete",dict(ref=dict(type="ref/prompt",name="debug_issue"))),
            ("completion/complete",dict(ref=dict(type="ref/prompt",name="debug_issue"),argument=dict(name="reference",value="a"))),
            ("tools/list",dict(_meta={"io.modelcontextprotocol/protocolVersion":"x"})),("ping",dict(_meta={"progressToken":"t"})),
            ("initialize",init()),("subscriptions/listen",dict(notifications=dict(toolsListChanged=True))),("ping",None)])]
        calls+=['{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":33}}',rpc(99,"ping"),
                '{"jsonrpc":"2.0","method":"nope"}','{"jsonrpc":"2.0","id":5,"result":{}}',rpc(1.5,"ping"),rpc("s","ping"),
                rpc(None,"ping"),'[{"jsonrpc":"2.0","id":1,"method":"ping"}]']
        groups=[
            [rpc(1,"nope"),rpc(2,"tools/call"),rpc(3,"notifications/initialized"),rpc(4,"tools/list"),rpc(5,"ping",raw="[]"),
             rpc(6,"initialize"),rpc(7,"initialize",raw="null"),rpc(8,"initialize",raw='{"protocolVersion":1}'),
             rpc(9,"initialize",raw='{"clientInfo":{"name":1}}'),rpc(10,"initialize",raw='{"protocolVersion":"1999"}'),rpc(11,"tools/list")],
            [rpc(1,"ping"),'[{"jsonrpc":"2.0","id":2,"method":"ping"},%s,{"jsonrpc":"2.0","id":3,"method":"nope"}]'%start("2024-11-05")[0],
             '[{"jsonrpc":"2.0","method":"notifications/initialized"}]','[{"jsonrpc":"2.0","id":4,"method":"tools/list","params":{"cursor":"x"}},{"jsonrpc":"2.0","id":5,"method":"resources/read","params":{"uri":"<x>"}}]'],
            matrix,calls,
            ['{"jsonrpc":"2.0","id":1,','"method":"ping"}',rpc(2,"ping")+" "+rpc(3,"ping")],
            ['{"jsonrpc":"2.0","id":1,"method":"ping"'],["not json"],['{"jsonrpc":"1.0","id":1,"method":"ping"}'],
            ['{"id":1,"method":"ping"}'],['{"jsonrpc":2,"id":1,"method":"ping"}'],['{"jsonrpc":"2.0","id":true,"method":"ping"}'],
            ['{"jsonrpc":"2.0","id":{},"method":"ping"}'],['{"jsonrpc":"2.0","id":1e400,"method":"ping"}'],
            ['{"jsonrpc":"2.0","id":1,"method":5}'],['{"jsonrpc":"2.0"}'],["[]"],["5"],
            [rpc(1,"ping",dict(x=json.loads("["*1001+"]"*1001)))],start()+['[{"jsonrpc":"2.0","id":1,"method":"ping"}]'],
        ]
        for write,keys in [(False,("GO_CLI","CLI")),(True,("GO_WRITE","WRITE_CLI"))]:
            for n,group in enumerate(groups+[start()+[rpc(1,"tools/call",dict(name="list_projects",arguments={}))]]):
                with self.subTest(write=write,group=n):
                    go,rust=[self.wire(os.environ[k],closed if n==len(groups) else url,group) for k in keys]
                    for a,b in zip(go,rust):
                        self.assertEqual(a,b)

    def test_mounts(self):
        """Every mount answers a GET the SDK's way before any session exists."""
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
        """Answers of the Go SDK's streamable HTTP handler, which Traceway mounts statefully at /mcp."""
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

        sse={"Content-Type":"text/event-stream","Cache-Control":"no-cache, no-transform","Connection":"keep-alive","X-Accel-Buffering":"no"}
        plain={"Content-Type":"text/plain; charset=utf-8","Cache-Control":None,"X-Accel-Buffering":None}
        empty={"Content-Type":None,"Cache-Control":None}
        res,_=ask("POST",rpc("initialize",init()))
        sid=res.getheader("Mcp-Session-Id")
        self.assertTrue(sid)
        ask("POST",rpc("notifications/initialized",id=None),Mcp_Session_Id=sid)
        res,_=ask("POST",rpc("initialize",init()),path="/mcp/write",token=writer)
        written=res.getheader("Mcp-Session-Id")
        versions="2026-07-28,2025-11-25,2025-06-18,2025-03-26,2024-11-05"
        event=lambda data:"event: message\ndata: "+data+"\n\n"
        for name,request,status,text,headers in [
                ("content type",dict(Content_Type="text/plain"),415,"Content-Type must be 'application/json'\n",plain),
                ("content type before session",dict(Content_Type="text/plain",Mcp_Session_Id="nope"),415,"Content-Type must be 'application/json'\n",plain),
                ("content type parameters",dict(Content_Type="Application/JSON; charset=utf-8"),200,event('{"jsonrpc":"2.0","id":1,"result":{}}'),sse),
                ("bad content type parameter",dict(Content_Type="application/json; charset"),415,"Content-Type must be 'application/json'\n",plain),
                ("accept",dict(Accept="application/json"),400,"Accept must contain both 'application/json' and 'text/event-stream'\n",plain),
                ("no accept",dict(Accept=None),400,"Accept must contain both 'application/json' and 'text/event-stream'\n",plain),
                ("wildcard accept",dict(Accept="*/*"),200,event('{"jsonrpc":"2.0","id":1,"result":{}}'),sse),
                ("unknown session",dict(Mcp_Session_Id="nope"),404,"session not found\n",plain),
                ("write session on the read path",dict(Mcp_Session_Id=written,token=writer),404,"session not found\n",plain),
                ("session of another user",dict(token=other),403,"session user mismatch\n",plain),
                ("protocol version",dict(Mcp_Protocol_Version="1999-01-01"),400,f"Bad Request: Unsupported protocol version (supported versions: {versions})\n",plain),
                ("protocol version without session",dict(Mcp_Protocol_Version="1999-01-01",Mcp_Session_Id=None,body=rpc("initialize",init())),400,f"Bad Request: Unsupported protocol version (supported versions: {versions})\n",plain),
                ("stateless protocol",dict(Mcp_Protocol_Version="2026-07-28"),400,'{"jsonrpc":"2.0","id":1,"error":{"code":-32022,"message":"protocol version \\"2026-07-28\\" is not supported by this server","data":{"supported":["2025-11-25","2025-06-18","2025-03-26","2024-11-05"],"requested":"2026-07-28"}}}',
                 {"Content-Type":"application/json","Cache-Control":None}),
                ("last event id",dict(Last_Event_ID="x"),400,"can't send Last-Event-ID for POST request\n",plain),
                ("empty body",dict(body=""),400,"POST requires a non-empty body\n",plain),
                ("empty body without session",dict(body="",Mcp_Session_Id=None),400,"POST requires a non-empty body\n",plain),
                ("not json",dict(body="nope"),400,"malformed payload: unmarshaling jsonrpc message: json: expected 'null' but found invalid token: nope\n",plain),
                ("truncated json",dict(body='{"jsonrpc":'),400,"malformed payload: unmarshaling jsonrpc message: unexpected EOF\n",plain),
                ("not an object",dict(body="1"),400,'malformed payload: unmarshaling jsonrpc message: json: cannot unmarshal "1" into Go value of type jsonrpc2.wireDecode\n',plain),
                ("version tag",dict(body=dict(jsonrpc="1.0",method="ping",id=1)),400,'malformed payload: invalid message version tag "1.0"; expected "2.0"\n',plain),
                ("id type",dict(body=dict(jsonrpc="2.0",method="ping",id=True)),400,"malformed payload: parse error: invalid ID type bool\n",plain),
                ("trailing comma",dict(body='{"a":1,}'),400,"malformed payload: unmarshaling jsonrpc message: json: unexpected trailing comma after object field: }\n",plain),
                ("missing colon",dict(body='{"jsonrpc" "2.0"}'),400,"malformed payload: unmarshaling jsonrpc message: json: expected ':' after object field key but found '\"': \"2.0\"}\n",plain),
                ("exponent",dict(body='{"jsonrpc":1e}'),400,"malformed payload: unmarshaling jsonrpc message: unexpected EOF\n",plain),
                ("only spaces",dict(body="   "),400,"malformed payload: unmarshaling jsonrpc message: EOF\n",plain),
                ("escape",dict(body='{"jsonrpc":"2.0","id":1,"method":"ping","params":{"a":"\\x"}}'),400,"malformed payload: unmarshaling jsonrpc message: json: invalid character 'x' in string escape code: \"\\x\"}}\n",plain),
                ("unicode escape",dict(body='{"jsonrpc":"2.0","id":1,"method":"ping","params":{"a":"\\ug234"}}'),400,
                 "malformed payload: unmarshaling jsonrpc message: json: parsing unicode code point: json: expected hexadecimal digit but found 'g': g234: g234\"}}\n",plain),
                ("control character",dict(body=b'{"jsonrpc":"2.0","id":1,"method":"ping","params":{"a":"x\ty"}}'),400,
                 "malformed payload: unmarshaling jsonrpc message: json: invalid character '\t' in string escape code: \"x\ty\"}}\n",plain),
                ("invalid utf-8",dict(body=b'{"jsonrpc":"2.0","id":1,"method":"ping","params":{"a":"\xff"}}'),200,event('{"jsonrpc":"2.0","id":1,"result":{}}'),sse),
                ("version type",dict(body='{"jsonrpc":2,"id":1,"method":"ping"}'),400,
                 'malformed payload: unmarshaling jsonrpc message: json: cannot unmarshal "2,\\"id\\":1,\\"method\\":\\"ping\\"}" into Go struct field jsonrpc2.wireDecode.jsonrpc of type string\n',plain),
                ("error code type",dict(body='{"jsonrpc":"2.0","id":1,"error":{"code":1.5}}'),400,
                 'malformed payload: unmarshaling jsonrpc message: json: cannot unmarshal "1.5" into Go struct field jsonrpc2.wireDecodejsonrpc2.WireError.error.code of type int64\n',plain),
                ("method type",dict(body='{"jsonrpc":"2.0","id":1,"method":12345678901234567890123456789012345}'),400,
                 'malformed payload: unmarshaling jsonrpc message: json: cannot unmarshal "12345678901234567890123456789012..." into Go value of type string\n',plain),
                ("numeric id range",dict(body='{"jsonrpc":"2.0","id":1e400,"method":"ping"}'),400,'malformed payload: parse error: invalid numeric ID "1e400"\n',plain),
                ("nested 129 deep",dict(body="["*129+"]"*129),400,
                 'malformed payload: unmarshaling jsonrpc message: json: cannot unmarshal "[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[..." into Go value of type jsonrpc2.wireDecode\n',plain),
                ("nested 1001 deep",dict(body="["*1001+"]"*1001),400,"malformed payload: unmarshaling jsonrpc message: json: exceeded maximum nesting depth of 1000\n",plain),
                ("deep params",dict(body='{"jsonrpc":"2.0","id":1,"method":"ping","params":{"_meta":{"x":'+"["*200+"]"*200+"}}}"),200,event('{"jsonrpc":"2.0","id":1,"result":{}}'),sse),
                ("params field type",dict(body='{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{"cursor": 5}}'),200,
                 event('{"jsonrpc":"2.0","id":1,"error":{"code":-32602,"message":"handling \'tools/list\': invalid params: unmarshaling \\"{\\\\\\"cursor\\\\\\": 5}\\" into a *mcp.ListToolsParams: json: cannot unmarshal \\"5}\\" into Go struct field mcp.ListToolsParams.cursor of type string"}}'),sse),
                ("prompt argument type",dict(body=rpc("prompts/get",dict(name="x",arguments=dict(a=5)))),200,
                 event('{"jsonrpc":"2.0","id":1,"error":{"code":-32602,"message":"handling \'prompts/get\': invalid params: unmarshaling \\"{\\\\\\"name\\\\\\": \\\\\\"x\\\\\\", \\\\\\"arguments\\\\\\": {\\\\\\"a\\\\\\": 5}}\\" into a *mcp.GetPromptParams: json: cannot unmarshal \\"5}}\\" into Go struct field mcp.GetPromptParamsmap[string]string.arguments.a of type string"}}'),sse),
                ("neither request nor response",dict(body=dict(jsonrpc="2.0")),400,"malformed payload: invalid request\n",plain),
                ("response",dict(body=dict(jsonrpc="2.0",id=4,result={})),202,"",empty),
                ("empty batch",dict(body="[]"),400,"malformed payload: empty batch\n",plain),
                ("batch",dict(body=[rpc("ping",id=5),rpc("notifications/initialized",id=None)]),200,event('{"jsonrpc":"2.0","id":5,"result":{}}'),sse),
                ("batch in 2025-06-18",dict(body=[rpc("ping")],Mcp_Protocol_Version="2025-06-18"),400,"JSON-RPC batching is not supported in 2025-06-18 and later (request version: 2025-06-18)\n",plain),
                ("unknown method",dict(body=rpc("foo/bar",{})),400,'JSON RPC not handled: "foo/bar" unsupported\n',plain),
                ("unknown notification",dict(body=rpc("notifications/foo",id=None)),400,'JSON RPC not handled: "notifications/foo" unsupported\n',plain),
                ("request without id",dict(body=rpc("tools/list",{},id=None)),400,'invalid request: missing id for "tools/list"\n',plain),
                ("notification with id",dict(body=rpc("notifications/initialized")),400,'invalid request: unexpected id for "notifications/initialized"\n',plain),
                ("missing params",dict(body=rpc("tools/call")),400,'invalid request: missing required "params"\n',plain),
                ("notification",dict(body=rpc("notifications/initialized",id=None)),202,"",empty),
                ("numeric id",dict(body='{"jsonrpc":"2.0","id":1e2,"method":"ping"}'),200,event('{"jsonrpc":"2.0","id":100,"result":{}}'),sse),
                ("params type",dict(body=rpc("ping",5)),200,event('{"jsonrpc":"2.0","id":1,"error":{"code":-32602,"message":"handling \'ping\': invalid params: unmarshaling \\"5\\" into a *mcp.PingParams: json: cannot unmarshal \\"5\\" into Go value of type mcp.PingParams"}}'),sse),
                ("null params",dict(body=rpc("tools/call")|{"params":None}),200,event('{"jsonrpc":"2.0","id":1,"error":{"code":-32600,"message":"handling \'tools/call\': invalid request: missing required \\"params\\""}}'),sse),
                ("unsupported method",dict(body=rpc("resources/subscribe",dict(uri="x"))),200,event('{"jsonrpc":"2.0","id":1,"error":{"code":-32601,"message":"method not found: \\"resources/subscribe\\""}}'),sse),
                ("log level",dict(body=rpc("logging/setLevel",dict(level="info"))),200,event('{"jsonrpc":"2.0","id":1,"result":{}}'),sse),
                ("unknown tool",dict(body=rpc("tools/call",dict(name="nope",arguments={}))),200,event('{"jsonrpc":"2.0","id":1,"error":{"code":-32602,"message":"unknown tool \\"nope\\""}}'),sse),
                ("second initialize",dict(body=rpc("initialize",init())),200,event('{"jsonrpc":"2.0","id":1,"error":{"code":-32603,"message":"duplicate \\"initialize\\" received"}}'),sse|{"Mcp-Session-Id":sid}),
                ("request before initialize",dict(Mcp_Session_Id=None,body=rpc("tools/list",{})),200,event('{"jsonrpc":"2.0","id":1,"error":{"code":-32600,"message":"method \\"tools/list\\" is invalid during session initialization"}}'),sse|{"Mcp-Session-Id":None}),
                ("ping before initialize",dict(Mcp_Session_Id=None),200,event('{"jsonrpc":"2.0","id":1,"result":{}}'),sse|{"Mcp-Session-Id":None}),
                ("notification before initialize",dict(Mcp_Session_Id=None,body=rpc("notifications/initialized",id=None)),202,"",empty),
                ("foreign host",dict(Host="example.com",Mcp_Session_Id=None,body=rpc("initialize",init())),403,'Forbidden: invalid Host header "example.com"\n',plain),
                ("GET accept",dict(method="GET",Accept="application/json"),400,"Accept must contain 'text/event-stream' for GET requests\n",plain),
                ("GET without session",dict(method="GET",Mcp_Session_Id=None),400,"Bad Request: GET requires an Mcp-Session-Id header\n",plain),
                ("GET unknown session",dict(method="GET",Mcp_Session_Id="nope"),404,"session not found\n",plain),
                ("GET another user",dict(method="GET",token=other),403,"session user mismatch\n",plain),
                ("GET protocol version",dict(method="GET",Mcp_Protocol_Version="1999-01-01"),400,f"Bad Request: Unsupported protocol version (supported versions: {versions})\n",plain),
                ("GET last event id",dict(method="GET",Last_Event_ID="x"),400,'malformed Last-Event-ID "x"\n',plain),
                ("GET replay",dict(method="GET",Last_Event_ID="abc_1"),400,"stream replay unsupported\n",plain),
                ("GET stream",dict(method="GET",stream=True),200,": ok\n\n",sse|{"X-Accel-Buffering":None}),
                ("second GET stream",dict(method="GET"),409,"stream ID conflicts with ongoing stream\n",plain),
                ("PUT",dict(method="PUT"),404,'{"error":"Not found"}',{"Content-Type":"application/json; charset=utf-8","Access-Control-Allow-Origin":None}),
                ("DELETE without session",dict(method="DELETE",Mcp_Session_Id=None),400,"Bad Request: DELETE requires an Mcp-Session-Id header\n",plain),
                ("DELETE another user",dict(method="DELETE",token=other),403,"session user mismatch\n",plain),
                ("DELETE protocol version",dict(method="DELETE",Mcp_Protocol_Version="1999-01-01"),400,f"Bad Request: Unsupported protocol version (supported versions: {versions})\n",plain),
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
