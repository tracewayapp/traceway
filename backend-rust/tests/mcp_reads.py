"""Invoke the complete read tool catalog from both stdio implementations."""
from datetime import datetime
import os
import unittest
from ai import payload
import cli_contract as contract
from mcp import Stdio, init
from native import frame, ROOT, HEX, SESSION
from server import AT, PAGE, WINDOW, fresh, iso, metrics, logs


class Reads(unittest.TestCase):
    def setUp(self):
        c=self.enterContext(fresh())
        org=c.register()["organizations"][0]["id"]
        root=f"organizations/{org}/"
        def post(path,body,status=201):
            return c.call("POST",path,body,status=status,scoped=True)
        for path,body in [("report",frame()),("otel/v1/logs",logs(3)),("otel/v1/metrics",metrics()),
                          ("otel/v1/traces",payload())]:
            c.call("POST",path,body,token=c.ingest)
        post(root+"teams",dict(name="Primary",memberUserIds=[1],projectIds=[c.project]))
        layer=dict(name="Day",rotationType="daily",rotationStart="2024-01-01",handoffTime="09:00",userIds=[1])
        post(root+"schedules",dict(name="Core",teamId=1,timezone="UTC",definition=dict(layers=[layer])))
        post(root+"escalation-policies",dict(name="Primary",definition=dict(steps=[
            dict(delayMinutes=2,targets=[dict(type="user",id=1)])])))
        post("notification-channels",dict(name="Page",channelType="escalation",config=dict(policyId=1)))
        post("notification-channels/1/test",{},200)
        post("post-mortems",dict(title="Outage"))
        post("synthetics/checks",dict(name="Paused",enabled=False,checkType="http",intervalSeconds=3600,
              timeoutSeconds=3,failureThreshold=2,config=dict(url="http://127.0.0.1:1/")))
        post(root+"status-pages",dict(name="Shop",slug="shop",isPublic=True,checkIds=[1],
              description="Checkout",customDomain="status.shop.example"))
        post(root+"status-pages",dict(name="Internal",slug="internal",checkIds=[1]))
        sli=dict(sliKind="endpoint",sliConfig=dict(good="availability"))
        post("slos",dict(sli,name="Availability",targetPercent=95,windowDays=7))
        def one(path):
            return post(path,dict(PAGE,**WINDOW),200)["data"][0]
        task=one("tasks")
        ai=one("ai-traces/trace?traceName=assistant")
        key=one("exception-stack-traces")["exceptionHash"]
        issue=post("exception-stack-traces/"+key,dict(PAGE,**WINDOW),200)["occurrences"][0]
        board=c.call("GET","dashboards",scoped=True)["dashboards"][0]
        def entity(row):
            return dict(id=row["id"],recorded_at=row["recordedAt"])
        times={"from":WINDOW["fromDate"],"to":WINDOW["toDate"]}
        org_id=dict(organization_id=org)
        self.args={k:org_id for k in ["list_teams","get_oncall_now","list_oncall_schedules",
                                    "list_organization_members","list_status_pages"]}
        self.args.update(export_dashboard=dict(id=board["id"]),get_ai_trace=entity(ai),
            get_check=dict(id=1),get_endpoint_request=dict(id=ROOT,recorded_at=iso(AT)),
            get_exception=dict(hash=key),get_exception_occurrence=entity(issue),
            get_oncall_schedule=dict(org_id,id=1),get_oncall_timeline=dict(org_id,id=1,**times),
            get_page=dict(id=1),get_post_mortem=dict(id=1),get_session=dict(id=SESSION,started_at=iso(AT)),
            get_slo=dict(id=1),get_slo_series=dict(id=1,data=WINDOW),
            get_slow_endpoint_config=dict(endpoint="GET /orders"),get_task=entity(task),
            get_trace=dict(id=HEX,recorded_at=iso(AT)),list_endpoint_requests=dict(endpoint="GET /orders"),
            list_notification_history=dict(data=PAGE),preview_sdk_config=dict(attributes={}),
            preview_slo=dict(data=sli),query_metrics=dict(queries=[dict(name="temp",aggregation="avg")]))
        browser=post("projects",dict(name="Browser",framework="react"))
        for tool in ["list_sdk_config_rules","preview_sdk_config"]:
            self.args.setdefault(tool,{})["project_id"]=browser["id"]
        self.args["list_escalation_policies"]=org_id
        self.clients=[]
        for key in ["GO_CLI","CLI"]:
            rpc=Stdio(os.environ[key],f"http://127.0.0.1:{c.conn.port}",c.token,c.project)
            self.addCleanup(rpc.close)
            rpc.call("initialize",**init())
            rpc.call("notifications/initialized")
            self.clients.append(rpc)
        self.tools=self.clients[0].call("tools/list")["tools"]
        for tool in self.tools:
            if "since" in tool["inputSchema"].get("properties",{}):
                self.args.setdefault(tool["name"],{}).update(times)

    def test_tags(self):
        args={"name":"temp","key":"room","from":WINDOW["fromDate"],"to":WINDOW["toDate"]}
        a,b=[rpc.call("tools/call",name="discover_metrics",arguments=args) for rpc in self.clients]
        self.assertFalse(a.get("isError"),a)
        self.assertEqual(contract.tool(a,b),[])

    def test_reads(self):
        self.assertEqual(len(self.tools),46)
        for tool in self.tools:
            key=tool["name"]
            with self.subTest(key=key):
                data=[]
                for rpc in self.clients:
                    result=rpc.call("tools/call",name=key,arguments=self.args.get(key,{}))
                    self.assertFalse(result.get("isError"),result)
                    data.append(result["structuredContent"])
                if key=="get_oncall_now":
                    # With a single user, the answer extends to the moving end of the search window.
                    a,b=[d["teams"][0]["schedules"][0].pop("until") for d in data]
                    self.assertLess(abs((datetime.fromisoformat(a)-datetime.fromisoformat(b)).total_seconds()),2)
                self.assertEqual(contract.differences(*data),[])


if __name__=="__main__":
    unittest.main()
