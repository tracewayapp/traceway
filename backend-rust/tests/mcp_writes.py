"""Exercise the extra write-edition tools with disposable accounts and local delivery only."""
import os
import re
import socket
import sqlite3
import unittest
from mcp import Stdio, init
from native import frame
from server import fresh, PAGE, WINDOW


class Writes(unittest.TestCase):
    def run_tools(self, binary):
        proxy=self.enterContext(socket.socket())
        proxy.bind(("127.0.0.1",0))
        c=self.enterContext(fresh(TWILIO_ACCOUNT_SID='test',TWILIO_AUTH_TOKEN='test',
            TWILIO_FROM_NUMBER='+12025550129',HTTPS_PROXY=f'http://127.0.0.1:{proxy.getsockname()[1]}'))
        org=dict(organization_id=c.register()["organizations"][0]["id"])
        rpc=Stdio(binary,f"http://127.0.0.1:{c.conn.port}",c.token,c.project)
        self.addCleanup(rpc.close)
        rpc.call("initialize",**init())
        rpc.call("notifications/initialized")
        replies={}
        def tool(key,**args):
            reply=rpc.call("tools/call",name=key,arguments=args)
            if reply.get("isError"):
                self.fail(f"{key} returned {reply['content'][0]['text'][:150]}")
            replies[key]=reply.get("structuredContent")
            return replies[key]
        def pair(kind,body,**opts):
            tool("create_"+kind,data=body,**opts)
            tool("update_"+kind,id=1,data=dict(body,name="Changed"),**opts)
        c.call("POST","report",frame(),token=c.ingest)
        key=c.call("POST","exception-stack-traces",dict(PAGE,**WINDOW),scoped=True)["data"][0]["exceptionHash"]
        for action in ["archive","unarchive"]:
            tool(action+"_exceptions",hashes=[key])
        tool("set_slow_endpoint",endpoint="GET /orders",offset_ms=300,reason="service budget")
        tool("create_post_mortem",title="Review",content_md="Initial",tags=["test"])
        tool("update_post_mortem",id=1,title="Final")
        stored=c.call("GET","post-mortems/1",scoped=True)
        self.assertEqual((stored["title"],stored["contentMd"],stored["tags"]),("Final","Initial",["test"]))
        web=c.call("POST","projects",dict(name="Browser",framework="react"),scoped=True,status=201)["id"]
        rule=dict(project_id=web,name="Capture",enabled=True,conditions={},settings=dict(enabled=True))
        created=tool("create_sdk_config_rule",**rule)
        tool("update_sdk_config_rule",**dict(rule,enabled=False,id=1,expected_updated_at=created["updatedAt"]))
        tool("reorder_sdk_config_rules",project_id=web,ids=[1])
        rules="sdk-config/rules?projectId="+web
        self.assertFalse(c.call("GET",rules)["data"][0]["enabled"])
        tool("delete_sdk_config_rule",project_id=web,id=1)
        self.assertEqual(c.call("GET",rules)["data"],[])
        tool("create_read_token",name="Limited",expires_in_days=2)
        listing=tool("list_personal_access_tokens")
        self.assertEqual(listing["data"][0]["name"],"Limited")
        board=c.call("GET","dashboards",scoped=True)["dashboards"][0]
        tool("create_dashboard_embed",id=board["id"],theme="dark",timeframe="24h")
        doc=c.call("GET",f"dashboards/{board['id']}/export",scoped=True)
        tool("import_dashboards",data=doc,mode="upsert")
        pair("team",dict(name="SRE"),**org)
        tool("set_team_members",**org,id=1,data=dict(userIds=[1]))
        tool("set_team_projects",**org,id=1,data=dict(projectIds=[c.project]))
        layer=dict(name="Day",rotationType="daily",rotationStart="2024-01-01",handoffTime="09:00",userIds=[1])
        pair("oncall_schedule",dict(name="Core",teamId=1,timezone="UTC",definition=dict(layers=[layer])),**org)
        tool("create_oncall_override",id=1,**org,data=dict(userId=1,startAt="2026-03-08T14:00:00Z",endAt="2026-03-08T16:00:00Z"))
        tool("delete_oncall_override",id=1,child_id=1,**org)
        tool("create_contact_method",data=dict(methodType="email",config=dict(email="owner@example.com")))
        tool("test_contact_method",id=1)
        tool("update_contact_method",id=1,data=dict(enabled=True))
        tool("set_user_notification_rules",data=dict(high=[dict(contactMethodId=1,delayMinutes=0)],low=[]))
        c.call("POST","contact-methods",dict(methodType="sms",config=dict(phoneNumber="+12025550123")),status=201)
        tool("resend_contact_method_code",id=2)
        db=sqlite3.connect(c.directory/"traceway.db")
        self.addCleanup(db.close)
        body,=db.execute("SELECT message FROM notification_outbox WHERE kind='verification' ORDER BY id DESC LIMIT 1").fetchone()
        code=re.search(r"code is (\d{6})",str(body))[1]
        tool("verify_contact_method",id=2,data=dict(code=code))
        tool("delete_contact_method",id=2)
        pair("escalation_policy",dict(name="Primary",definition=dict(steps=[
            dict(delayMinutes=2,targets=[dict(type="user",id=1)])])),**org)
        pair("notification_channel",dict(name="Page",channelType="escalation",config=dict(policyId=1)))
        tool("test_notification_channel",id=1)
        tool("acknowledge_page",id=1)
        tool("resolve_page",id=1)
        self.assertEqual(c.call("GET","pages/open-count",scoped=True)["count"],0)
        pair("notification_rule",dict(name="Errors",channelId=1,ruleType="new_error",config={}))
        tool("set_notification_rule_enabled",id=1,enabled=True)
        tool("snooze_notification_rule",id=1,duration_minutes=60)
        pair("slo",dict(name="Availability",sliKind="endpoint",sliConfig=dict(good="availability"),targetPercent=95,windowDays=7))
        pair("check",dict(name="Paused",enabled=False,checkType="http",intervalSeconds=3600,
              timeoutSeconds=3,failureThreshold=2,config=dict(url="http://127.0.0.1:1/")))
        tool("run_check",id=1)
        page=dict(name="Status",slug="status",checkIds=[1])
        made=tool("create_status_page",data=page,**org)
        self.assertEqual((made["isPublic"],made["checkIds"]),(False,[1]))
        tool("update_status_page",id=1,**org,data=dict(page,name="Changed",isPublic=True,
             customDomain="Status.Example.com",expectedUpdatedAt=made["updatedAt"]))
        pages=f"organizations/{org['organization_id']}/status-pages"
        self.assertEqual([(p["name"],p["isPublic"],p["customDomain"]) for p in c.call("GET",pages)["statusPages"]],
                         [("Changed",True,"status.example.com")])
        tool("delete_status_page",id=1,**org)
        self.assertEqual(c.call("GET",pages)["statusPages"],[])
        for k in ["check","slo","notification_rule","notification_channel","escalation_policy","oncall_schedule","team"]:
            tool("delete_"+k,id=1,**(org if k in ["escalation_policy","oncall_schedule","team"] else {}))
        self.assertEqual(len(replies),54)
        self.assertEqual(c.call("GET","synthetics/checks",scoped=True)["checks"],[])
        return replies

    def test_writes(self):
        go,rust=[self.run_tools(os.environ[k]) for k in ["GO_WRITE","WRITE_CLI"]]
        for k in go:
            with self.subTest(key=k):
                self.assertEqual(sorted(go[k]),sorted(rust[k]))
                for field in ("status","updated","created","hashes","archivedIssue","queued","success","enabled",
                              "title","contentMd","tags","verified","name","offsetMs","endpoint","scope",
                              "slug","isPublic","checkIds","description","customDomain"):
                    # An objective's status is the SLO worker's, which may have run between the two calls.
                    if not (field=="status" and k.endswith("_slo")):
                        self.assertEqual(go[k].get(field),rust[k].get(field),field)


if __name__=="__main__":
    unittest.main()
