"""Compare the text a terminal user sees from both CLIs against one database."""
import json
import os
import subprocess
import tempfile
import unittest
import cli_contract as contract
from native import frame, ROOT, HEX, SESSION
from ai import payload
from server import AT, PAGE, WINDOW, iso, REGISTRATION, fresh, logs, metrics


class Tables(unittest.TestCase):
    def test_tables(self):
        c=self.enterContext(fresh())
        c.register()
        batch=logs(4)
        event=batch["resourceLogs"][0]["scopeLogs"][0]["logRecords"][0]
        event.pop("body")
        event["eventName"]="cart.click"
        for path,body in [("report",frame()),("otel/v1/logs",batch),("otel/v1/metrics",metrics())]:
            c.call("POST",path,body,token=c.ingest)
        c.call("POST","post-mortems",dict(title="Outage",tags=["database","night"]),status=201,scoped=True)
        c.call("POST","synthetics/checks",dict(name="Paused",enabled=False,checkType="http",
                intervalSeconds=3600,timeoutSeconds=3,failureThreshold=2,config=dict(url="http://127.0.0.1:1/")),
                scoped=True,status=201)
        c.call("POST","organizations/1/status-pages",dict(name="Shop status",slug="shop",isPublic=True,
                checkIds=[1],description="Checkout and search",customDomain="status.shop.example"),status=201)
        c.call("POST","organizations/1/status-pages",dict(name="Internal",slug="internal",checkIds=[1]),status=201)
        env=dict(PATH=os.environ["PATH"],HOME=self.enterContext(tempfile.TemporaryDirectory()),
                 TRACEWAY_TOKEN=c.token, TRACEWAY_PROJECT=c.project,TRACEWAY_URL=f"http://127.0.0.1:{c.conn.port}")
        subprocess.run([os.environ["GO_CLI"],"login","--url",env["TRACEWAY_URL"],"--username",
                        REGISTRATION["email"],"--password-stdin"],input=REGISTRATION["password"]+"\n",
                       check=True,env=env,text=True,capture_output=True)
        def invoke(binary,args):
            p=subprocess.run([binary,*args,"--project",c.project,"--output","table"],env=env,capture_output=True,text=True,timeout=10)
            self.assertEqual(p.returncode,0,p.stderr)
            return p.stdout
        for args in [["logs","query","--fields","timestamp"],["projects","list","--fields","name"]]:
            self.assertEqual(*[invoke(os.environ[key],args) for key in ["GO_CLI","CLI"]])
        for args in [["monitors","list","--fields","checks"],["monitors","list","--fields","id"],
                     ["logs","query","--fields","body"],["projects","list","--fields","name"],
                     ["logs","query","--search","missing","--fields","pagination"]]:
            with self.subTest(fields=args):
                self.assertEqual(*[json.loads(subprocess.check_output([os.environ[key],*args,
                    "--project",c.project,"--output","json"],env=env,timeout=10)) for key in ["GO_CLI","CLI"]])
        cases=["projects list","logs query","logs query --search missing","endpoints list","endpoints chart",
               "sessions list","exceptions list","metrics query --name temp --whole-range",
               "metrics query --name unknown","alerts list","monitors list","post-mortems list","pages list",
               "profiles list","version"]
        when=["--recorded-at",iso(AT)]
        def top(path):
            return c.call("POST",path,dict(PAGE,**WINDOW),scoped=True)["data"][0]
        task=top("tasks")
        key=top("exception-stack-traces")["exceptionHash"]
        occ=c.call("POST","exception-stack-traces/"+key,PAGE,scoped=True)["occurrences"][0]
        c.call("POST","otel/v1/traces",payload(),token=c.ingest)
        ai=top("ai-traces/trace?traceName=assistant")
        for args in [x.split() for x in cases]+[
                ["status-pages","list","--organization","1"],
                ["status-pages","list","--organization","1","--fields","name,slug"],
                ["endpoints","requests","GET /orders"],["endpoints","slow","GET /orders"],
                ["endpoints","show",ROOT,*when],["traces","show",HEX,*when],
                ["tasks","show",task["id"],*when],["sessions","show",SESSION,"--started-at",iso(AT)],
                ["exceptions","show",key],["exceptions","show",key[:8].upper()],
                ["exceptions","occurrence",occ["id"],*when],
                ["ai-traces","show",ai["id"],"--recorded-at",ai["recordedAt"]]]:
            with self.subTest(args=args):
                go,rust=[invoke(os.environ[key],args) for key in ["GO_CLI","CLI"]]
                self.assertEqual(contract.output(go,rust),[])
        def raw(binary,args,mode):
            p=subprocess.run([binary,*args,"--project",c.project,"--output",mode],env=env,capture_output=True,
                             text=True,timeout=10)
            self.assertEqual(p.returncode,0,p.stderr)
            return p.stdout
        for args in [x.split() for x in cases if x!="metrics query --name temp --whole-range"]+[
                ["endpoints","requests","GET /orders"],["endpoints","slow","GET /orders"],
                ["status-pages","list","--organization","1"],["exceptions","show",key],
                ["exceptions","occurrence",occ["id"],*when],["tasks","show",task["id"],*when],
                ["endpoints","show",ROOT,*when],["sessions","show",SESSION,"--started-at",iso(AT)],
                ["ai-traces","show",ai["id"],"--recorded-at",ai["recordedAt"]],["traces","show",HEX,*when],
                ["exceptions","list","--fields","count,exceptionHash"],["monitors","list","--fields","checks"]]:
            for mode in ("json","yaml"):
                with self.subTest(args=args,mode=mode):
                    go,rust=[raw(os.environ[key],args,mode) for key in ["GO_CLI","CLI"]]
                    self.assertEqual(contract.output(go,rust,as_yaml=mode=="yaml"),[])


if __name__=="__main__":
    unittest.main()
