"""Both editions, with isolated profiles and a real disposable server."""
import json
import os
from pathlib import Path
import statistics
import subprocess
import sys
import tempfile
import time
import unittest

from server import fresh, logs, metrics, REGISTRATION


class Cli(unittest.TestCase):
    def setUp(self):
        self.home = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.env = dict(PATH=os.environ["PATH"], HOME=str(self.home),
                        XDG_STATE_HOME=str(self.home / "state"), XDG_CONFIG_HOME=str(self.home / "config"))
        self.c = self.enterContext(fresh())
        self.org = self.c.register()["organizations"][0]["id"]
        self.c.call("POST", "otel/v1/logs", logs(4), token=self.c.ingest)
        self.c.call("POST", "otel/v1/metrics", metrics(), token=self.c.ingest)

    def cli(self, *args, write=False, code=0, stdin=""):
        binary = os.environ["WRITE_CLI" if write else "CLI"]
        p = subprocess.run([binary, *args], env=self.env, input=stdin, text=True,
                           timeout=15, capture_output=True)
        self.assertEqual(p.returncode, code, p.stderr)
        if code:
            self.assertFalse(p.stdout)
            err = json.loads(p.stderr)
            self.assertEqual(err["exit_code"], code)
            return err["error"]
        if p.stdout.startswith(("{", "[")):
            return json.loads(p.stdout)
        return p.stdout

    def login(self, write=False):
        self.cli("login", "--url", f"http://127.0.0.1:{self.c.conn.port}", "--username",
                 REGISTRATION["email"], "--password-stdin", stdin=REGISTRATION["password"]+"\n", write=write)
        name = "traceway-write" if write else "traceway"
        path = self.home / "state" / name / "state.json"
        self.assertEqual(path.stat().st_mode & 0o777, 0o600)
        state = json.loads(path.read_text())
        self.assertEqual(list(state), ["current_profile", "profiles"])
        profile = state["profiles"]["default"]
        order = ["jwt", "refresh_token", "token_expires_at", "credential_kind", "current_project_id"]
        self.assertEqual(list(profile), [k for k in order if k in profile])
        self.assertTrue(profile["refresh_token"].startswith("twr_"))
        return profile

    def test_setup(self):
        info=self.c.call("POST","setup-tokens",dict(organizationId=self.org),status=201)
        plan=self.home/"setup.json"
        plan.write_text(json.dumps(dict(url=info["backendUrl"],projects=[
            dict(name="Mobile",framework="ios",envFile="app/keys.xcconfig",envVar="APP_TOKEN",uploadTokenEnvFile=".env.upload"),
            dict(name="Android",framework="android",envFile="local.properties",envVar="traceway.token")])))
        with subprocess.Popen([os.environ["CLI"],"setup","apply","--plan",str(plan),"--token-stdin","--wait-timeout","15s"],
                env=self.env,stdin=subprocess.PIPE,stdout=subprocess.PIPE,stderr=subprocess.PIPE,text=True) as proc:
            proc.stdin.write(info["token"]+"\n")
            proc.stdin.flush()
            proc.stdin.close()
            proc.stdin=None
            for _ in range(80):
                draft=self.c.call("GET",f"setup/drafts?organizationId={self.org}")["draft"]
                if draft or proc.poll() is not None:
                    break
                time.sleep(.05)
            if draft:
                decision=self.c.call("POST","setup/drafts/"+draft["id"]+"/approve",{})
            out,err=proc.communicate(timeout=18)
            self.assertEqual(proc.returncode,0,err)
        project=decision["projects"][0]
        for secret in [project["token"],project["sourceMapToken"],info["token"]]:
            self.assertNotIn(secret,out+err)
        self.assertEqual(json.loads(out)["projects"][0]["envResult"],"created")
        self.assertIn("APP_TOKEN="+project["token"],(self.home/"app/keys.xcconfig").read_text())
        self.assertIn("APP_URL=http:/$()/",(self.home/"app/keys.xcconfig").read_text())
        self.assertIn("TRACEWAY_UPLOAD_TOKEN="+project["sourceMapToken"],(self.home/".env.upload").read_text())
        self.assertIn("traceway.url="+info["backendUrl"],(self.home/"local.properties").read_text())

    def test_pages(self):
        import paging
        paging.setup(self.c,self.org)
        self.c.call("PUT",f"organizations/{self.org}/agent-access",dict(agentWriteEnabled=True))
        for write in [False, True]:
            self.login(write=write)
            self.cli("projects","use",self.c.project,write=write)
            self.assertEqual(self.cli("pages","list",write=write)["data"][0]["id"],1)
            self.assertEqual(self.cli("pages","show","1",write=write)["page"]["status"],"open")
        self.cli("pages","ack","1","--yes",write=True)
        self.cli("pages","resolve","1","--yes","--archive-issue",write=True)
        self.assertEqual(self.cli("pages","list","--status","resolved")["data"][0]["status"],"resolved")

    def test_documents(self):
        doc = dict(name="Offline", widgets=[])
        self.assertTrue(self.cli("dashboards","validate","--file","-",stdin=json.dumps(doc))["valid"])
        self.cli("dashboards","validate","--file","-",stdin='{"name":"bad"}',code=2)
        for write in [False, True]:
            self.login(write=write)
            self.cli("projects","use",self.c.project,write=write)
            row, = self.cli("dashboards","list",write=write)["dashboards"]
            self.assertEqual(self.cli("dashboards","export",str(row["id"]),write=write)["name"],row["name"])
            self.assertTrue(self.cli("dashboards","library",write=write)["organizations"])
        def change(*args, **kw):
            return self.cli(*args,"--yes",write=True,**kw)
        link = change("dashboards","embed",str(row["id"]),"--tag","room=A","--theme","light")
        self.assertIn("theme=light#token=",link["url"])
        self.c.call("PUT",f"organizations/{self.org}/agent-access",dict(agentWriteEnabled=True))
        self.assertEqual(change("dashboards","import","--file","-",stdin=json.dumps(doc))["created"],1)
        p = "post-mortems"
        item = change(p,"create","--title","Outage","--tag","Server","--content-file","-",stdin="Draft")
        key = str(item["id"])
        self.assertEqual(self.cli(p,"show",key)["contentMd"],"Draft")
        change(p,"update",key,"--content-file","-",stdin="bad",code=2)
        result = change(p,"update",key,"--title","Edited")
        self.assertEqual(result["contentMd"],"Draft")
        result = change(p,"update",key,"--content-file","-","--expected-updated-at",result["updatedAt"],stdin="Final")
        self.assertEqual(result["contentMd"],"Final")
        row, = self.cli(p,"list","--tag","server","--search","Edited")["data"]
        self.assertEqual(row["id"],item["id"])

    def test_details(self):
        from native import frame, ROOT, HEX, SESSION
        from server import iso, AT
        self.c.call("POST","report",frame(),token=self.c.ingest)
        self.login()
        self.cli("projects","use",self.c.project)
        requests = self.cli("endpoints","requests","GET /orders","--search","north")
        self.assertEqual(requests["data"][0]["id"],ROOT)
        when = ["--recorded-at",iso(AT)]
        self.assertTrue(self.cli("endpoints","show",ROOT,*when)["hasSpans"])
        self.assertIn("GET /orders",self.cli("endpoints","chart")["endpoints"])
        self.assertEqual(self.cli("traces","show",HEX,*when)["nodes"][0]["endpoint"]["id"],ROOT)
        tasks = self.c.call("POST","tasks",dict(pagination=dict(page=1,pageSize=20),
                            fromDate=iso(AT-60),toDate=iso(AT+120)),scoped=True)
        self.assertEqual(self.cli("tasks","show",tasks["data"][0]["id"],*when)["task"]["taskName"],"cleanup")
        self.assertEqual(self.cli("sessions","list")["data"][0]["id"],SESSION)
        self.assertEqual(self.cli("sessions","show",SESSION,"--started-at",iso(AT))["session"]["id"],SESSION)

    def test_sdk(self):
        from sdk import rule
        browser=self.c.call("POST","projects",dict(name="Browser",framework="react"),scoped=True,status=201)
        self.c.call("PUT",f"organizations/{self.org}/agent-access",dict(agentWriteEnabled=True))
        self.login(True)
        self.cli("projects","use",browser["id"],write=True)
        def run(*args,body=None):
            data=[] if body is None else ["--file","-"]
            return self.cli("opamp",*args,*data,"--yes",write=True,stdin=json.dumps(body))
        a=run("rules","create",body=dict(rule("stream"),conditions={}))
        key=str(a["id"])
        self.assertEqual(run("rules","list")["data"][0]["id"],a["id"])
        self.assertEqual(run("preview",body={"attributes":{}})["settings"]["signals"]["console"]["mode"],"stream")
        run("rules","update",key,"--expected-updated-at",a["updatedAt"],body=dict(rule("buffer"),conditions={}))
        run("rules","reorder",key)
        run("rules","delete",key)
        self.assertEqual(run("rules","list")["data"],[])

    def test_account(self):
        self.assertEqual(self.cli("version"), {"version":"dev"})
        self.assertEqual(self.cli("projects","list",code=4), "not_authenticated")
        profile = self.login()
        self.assertEqual(self.cli("profiles", "list")["current"], "default")
        self.assertEqual(self.cli("projects","list"), [dict(id=self.c.project,name="Orders",role="owner",
                                                            organizationId=self.org)])
        self.assertEqual(self.cli("logs","query",code=2), "no_project")
        self.c.call("GET", "me/preferences", token=profile["jwt"], status=403)
        self.cli("logout")
        self.cli("projects","list",code=4)
        self.c.call("POST","auth/token",dict(grant_type="refresh_token",
                    refresh_token=profile["refresh_token"]),status=400)

    def test_queries(self):
        self.login()
        self.cli("projects","use",self.c.project)
        for args, error in [(("--page","0"),"usage_error"), (("--page-size","101"),"usage_error"),
                            (("--since","abc"),"invalid_time_range"), (("--sort-direction","bad"),"usage_error")]:
            self.assertEqual(self.cli("logs","query",*args,code=2),error)
        page = self.cli("logs","query","--min-severity","17","--since","1h","--fields","body")
        self.assertEqual(page["data"],[{"body":"Order 2"},{"body":"Order 0"}])
        self.assertEqual(page["pagination"]["total"],2)
        q = self.cli("metrics","query","--name","temp","--whole-range","--tag","room=A","--aggregation","sum")
        self.assertEqual(q["results"][0]["series"]["__all__"][0]["value"],3)

        q = self.cli("metrics","query","--promql","sum(max_over_time(temp[1h]))","--whole-range")
        self.assertEqual(q["results"][0]["series"]["__all__"][0]["value"],2)

    def test_issues(self):
        from issues import batch, ID, HASH
        from server import AT, iso
        self.c.call("POST", "otel/v1/logs", batch(), token=self.c.ingest)
        self.login()
        self.cli("projects", "use", self.c.project)
        items = self.cli("exceptions", "list", "--fields", "count,exceptionHash")["data"]
        self.assertEqual(items[-1], {"count": 2, "exceptionHash": HASH})
        info = self.cli("exceptions", "show", HASH)
        self.assertEqual(info["occurrences"][0]["id"], ID)
        self.assertNotIn("projectId", info["occurrences"][0])
        self.cli("exceptions", "occurrence", ID, code=2)
        item = self.cli("exceptions", "occurrence", ID, "--recorded-at", iso(AT + 1))
        self.assertEqual(item["exception"]["exceptionHash"], HASH)

    def test_members(self):
        self.login()
        self.cli("projects", "use", self.c.project)
        self.cli("organization-members", "list", code=2)
        owner, = self.cli("organization-members", "list", "--organization", str(self.org))
        self.assertEqual(owner["role"], "owner")
        self.cli("organization-members", "list", "--organization", "998", code=4)

    def test_endpoints(self):
        from traces import batch
        self.c.call("POST","otel/v1/traces",batch(),token=self.c.ingest)
        self.login()
        self.cli("projects","use",self.c.project)
        items=self.cli("endpoints","list","--fields","endpoint,count")["data"]
        self.assertEqual(items,[{"endpoint":"GET /items","count":1}])
        self.assertEqual(self.cli("endpoints","slow","GET /items")["offsetMs"],0)

    def test_write(self):
        self.login(write=True)
        self.cli("projects","list",code=4)
        self.cli("projects","use",self.c.project,write=True)
        args = ["endpoints","mark-slow","GET /orders","--offset-ms","200","--reason","batch"]
        self.cli(*args,write=True,code=2)
        self.cli(*args,"--yes",write=True,code=4)
        self.c.call("PUT",f"organizations/{self.org}/agent-access",dict(agentWriteEnabled=True))
        marked = self.cli(*args,"--yes",write=True)
        self.assertEqual(marked["offsetMs"],200)
        self.assertEqual(list(marked),["action","endpoint","message","offsetMs"])
        self.assertEqual(self.c.call("GET","endpoints/slow?endpoint=GET%20%2Forders",scoped=True),
                         {"offsetMs":200,"reason":"batch"})

    def test_oncall(self):
        from server import PAGE, WINDOW
        self.c.call("PUT", f"organizations/{self.org}/agent-access", dict(agentWriteEnabled=True))
        for edit in (True, False):
            self.login(write=edit)
            self.cli("projects", "use", self.c.project, write=edit)

        def run(resource, action, *args, body=None, edit=False):
            opts = []
            if resource in ("teams", "schedules", "escalation-policies") or action == "now":
                opts.extend(["--organization", str(self.org)])
            if body is not None:
                opts.extend(["--file", "-"])
            if edit:
                opts.append("--yes")
            return self.cli(resource, action, *args, *opts, write=edit,
                            stdin=json.dumps(body) if body is not None else "")

        def change(*args, **kwargs):
            return run(*args, **kwargs, edit=True)

        def create_and_rename(resource, name, **spec):
            change(resource, "create", body=dict(name="Initial", **spec))
            change(resource, "update", "1", body=dict(name=name, **spec))

        create_and_rename("teams", "SRE")
        change("teams", "set-members", "1", body=dict(userIds=[1]))
        change("teams", "set-projects", "1", body=dict(projectIds=[self.c.project]))
        self.assertEqual(run("teams", "list")["teams"][0]["name"], "SRE")
        layer = dict(name="Day", rotationType="daily", rotationStart="2024-01-01",
                     handoffTime="09:00", userIds=[1])
        create_and_rename("schedules", "Primary", teamId=1, timezone="UTC", definition=dict(layers=[layer]))
        self.assertEqual(run("schedules", "list")["schedules"][0]["name"], "Primary")
        self.assertEqual(run("schedules", "show", "1")["schedule"]["timezone"], "UTC")
        change("schedules", "create-override", "1", body=dict(
            userId=1, startAt="2026-03-08T14:00:00Z", endAt="2026-03-08T16:00:00Z"))
        timeline = run("schedules", "timeline", "1", "--from", "2026-03-08T00:00:00Z",
                       "--to", "2026-03-09T00:00:00Z")
        self.assertTrue(any(shift["isOverride"] for shift in timeline["final"]))
        change("schedules", "delete-override", "1", "1")
        self.assertEqual(run("schedules", "show", "1")["overrides"], [])
        self.assertEqual(run("oncall", "current")["oncall"][0]["userId"], 1)
        self.assertTrue(run("oncall", "now"))
        create_and_rename("escalation-policies", "Critical", definition=dict(
            steps=[dict(delayMinutes=2, targets=[dict(type="schedule", id=1)])]))
        self.assertEqual(run("escalation-policies", "list")["policies"][0]["name"], "Critical")
        change("contact-methods", "create", body=dict(methodType="email", config=dict(email="owner@example.com")))
        change("contact-methods", "update", "1", body=dict(enabled=True))
        self.assertTrue(run("contact-methods", "list")["methods"][0]["enabled"])
        chains = dict(high=[dict(contactMethodId=1, delayMinutes=0)], low=[])
        change("notification-chains", "replace", body=chains)
        self.assertEqual(run("notification-chains", "show")["high"], [dict(chains["high"][0], id=1)])
        change("notification-chains", "replace", body=dict(high=[], low=[]))
        change("contact-methods", "delete", "1")
        self.assertEqual(run("notification-history", "list", body=PAGE)["data"], [])
        sli = dict(sliKind="endpoint", sliConfig=dict(good="availability"))
        self.assertEqual(run("slos", "preview", body=sli)["total"], 0)
        create_and_rename("slos", "API", targetPercent=95, windowDays=7, **sli)
        self.assertEqual(run("slos", "show", "1")["slo"]["name"], "API")
        self.assertEqual(run("slos", "series", "1", body=dict(WINDOW, intervalMinutes=1))["buckets"], [])
        for resource, key in (("slos", "slos"), ("escalation-policies", "policies"),
                              ("schedules", "schedules"), ("teams", "teams")):
            change(resource, "delete", "1")
            self.assertEqual(run(resource, "list")[key], [])

    def test_status_pages(self):
        self.c.call("PUT", f"organizations/{self.org}/agent-access", dict(agentWriteEnabled=True))
        check = dict(name="API", checkType="http", config=dict(url="http://127.0.0.1:1/"),
                     enabled=False, intervalSeconds=60, timeoutSeconds=1, failureThreshold=1)
        self.c.call("POST", "synthetics/checks", check, scoped=True, status=201)
        for edit in (True, False):
            self.login(write=edit)
        org = ["--organization", str(self.org)]
        page = dict(name="Shop", slug="shop", checkIds=[1])

        def validate(action, body, *args, code=0):
            return self.cli("status-pages", "validate", action, *args, *org, "--file", "-",
                            stdin=json.dumps(body), code=code)

        def change(action, *args, body=None, code=0):
            opts = ["--file", "-"] if body is not None else []
            return self.cli("status-pages", action, *args, *org, *opts, "--yes", write=True,
                            stdin=json.dumps(body) if body is not None else "", code=code)

        def pages():
            return self.cli("status-pages", "list", *org)["statusPages"]

        self.assertTrue(validate("create", page)["valid"])
        self.assertTrue(validate("update", dict(page, expectedUpdatedAt="2026-01-01T00:00:00Z"), "1")["valid"])
        for action, body in [("create", dict(page, typo=1)), ("create", dict(name="Shop", slug="shop")),
                             ("create", dict(page, checkIds=[])), ("create", dict(page, checkIds=[0])),
                             ("create", dict(page, isPublic="yes")), ("create", dict(page, name=" ")),
                             ("create", dict(page, expectedUpdatedAt="2026-01-01T00:00:00Z")),
                             ("update", page), ("update", dict(page, expectedUpdatedAt="yesterday"))]:
            with self.subTest(action=action, body=body):
                self.assertEqual(validate(action, body, *(["1"] if action == "update" else []), code=2), "usage_error")
        self.assertEqual(self.cli("status-pages", "list", code=2), "usage_error")
        self.assertEqual(pages(), [])
        self.assertEqual(change("create", body=page, code=2), "no_project")
        self.cli("projects", "use", self.c.project, write=True)
        self.assertEqual(self.cli("status-pages", "create", *org, "--file", "-", write=True,
                                  stdin=json.dumps(page), code=2), "usage_error")
        made = change("create", body=page)
        self.assertEqual((made["name"], made["slug"], made["isPublic"], made["checkIds"]), ("Shop", "shop", False, [1]))
        self.assertEqual(pages(), [made])
        stale = dict(page, name="Late", expectedUpdatedAt="2020-01-01T00:00:00Z")
        self.assertEqual(change("update", "1", body=stale, code=1), "api_error")
        change("update", "1", body=page, code=2)
        saved = change("update", "1", body=dict(page, name="Store", isPublic=True, customDomain="Status.Example.com",
                                                expectedUpdatedAt=made["updatedAt"]))
        self.assertEqual((saved["name"], saved["isPublic"], saved["customDomain"]), ("Store", True, "status.example.com"))
        self.assertEqual(pages(), [saved])
        self.assertEqual(change("update", "9", body=dict(page, expectedUpdatedAt=saved["updatedAt"]), code=5), "not_found")
        self.assertEqual(self.cli("status-pages", "delete", "1", *org, write=True, code=2), "usage_error")
        change("delete", "1")
        self.assertEqual(pages(), [])
        self.assertEqual(change("delete", "1", code=5), "not_found")

    def test_operations(self):
        check = {"name":"API","checkType":"http","config":{"url":"http://127.0.0.1:1/"},
                 "enabled":False,"intervalSeconds":60,"timeoutSeconds":1,"failureThreshold":1}
        for resource,body in [
            ("monitors",check),
            ("channels",dict(name="Sink",channelType="webhook",config={})),
            ("alerts",dict(name="Down",channelId=1,ruleType="check_down",config={})),
            ("notification-chains",dict(high=[],low=[])),
            ("slos",dict(name="Uptime",targetPercent=99.9,windowDays=30,sliKind="monitor",sliConfig={}))]:
            args=(resource,"validate","replace" if resource=="notification-chains" else "create","--file","-")
            self.assertTrue(self.cli(*args,stdin=json.dumps(body))["valid"])
            self.assertEqual(self.cli(*args,stdin=json.dumps(dict(body,typo=1)),code=2),"usage_error")
        self.login(write=True)
        self.cli("projects","use",self.c.project,write=True)
        self.c.call("PUT",f"organizations/{self.org}/agent-access",dict(agentWriteEnabled=True))
        def write(*args, body=None):
            extra=["--file","-"] if body else []
            return self.cli(*args,*extra,"--yes",write=True,stdin=json.dumps(body) if body else "")
        self.assertEqual(write("monitors","create",body=check)["name"],"API")
        self.assertFalse(write("monitors","show","1")["check"]["enabled"])
        self.assertEqual(write("monitors","update","1",body=dict(check,name="Updated"))["name"],"Updated")
        self.assertEqual(len(write("monitors","list")["checks"]),1)
        self.assertTrue(write("monitors","delete","1")["deleted"])
        self.assertTrue(write("channels","create",body=dict(name="Sink",channelType="webhook",config=dict(url=check["config"]["url"])))["enabled"])
        self.assertEqual(write("channels","list")["channels"][0]["name"],"Sink")
        self.assertTrue(write("alerts","create",body=dict(name="Down",channelId=1,ruleType="check_down",config={}))["enabled"])
        self.assertFalse(write("alerts","disable","1")["enabled"])
        self.assertTrue(write("alerts","enable","1")["enabled"])
        self.assertTrue(write("alerts","snooze","1","--minutes","15")["snoozedUntil"])
        self.assertEqual(write("alerts","list")["rules"][0]["name"],"Down")
        self.assertTrue(write("alerts","delete","1")["deleted"])
        self.assertTrue(write("channels","delete","1")["deleted"])

    def test_device(self):
        import re
        import selectors
        url = f"http://127.0.0.1:{self.c.conn.port}"
        self.cli("login", "--url", url, code=2)
        with subprocess.Popen([os.environ["CLI"], "login", "--url", url, "--no-browser"],
                              env=self.env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT) as p:
            try:
                with selectors.DefaultSelector() as selector:
                    selector.register(p.stdout, selectors.EVENT_READ)
                    data = b""
                    deadline = time.monotonic() + 10
                    while b"Waiting for authorization" not in data:
                        self.assertTrue(selector.select(max(0, deadline - time.monotonic())))
                        chunk = os.read(p.stdout.fileno(), 4096)
                        self.assertTrue(chunk)
                        data += chunk
                    code = re.search(rb"[A-Z0-9]{4}-[A-Z0-9]{4}", data).group().decode()
                    self.c.call("POST", "device/approve", dict(user_code=code))
                self.assertEqual(p.wait(timeout=12), 0)
            finally:
                if p.poll() is None:
                    p.kill()
        self.assertEqual(self.cli("projects", "list")[0]["id"], self.c.project)

    def test_archive(self):
        from issues import batch, HASH
        self.c.call("POST", "otel/v1/logs", batch(), token=self.c.ingest)
        self.login(write=True)
        self.cli("projects", "use", self.c.project, write=True)
        self.c.call("PUT", f"organizations/{self.org}/agent-access", dict(agentWriteEnabled=True))
        self.cli("exceptions", "archive", HASH, write=True, code=2)
        for action, count in [("archive", 2), ("unarchive", 3)]:
            result = self.cli("exceptions", action, HASH, "--yes", write=True)
            self.assertEqual(result, {"action":action,"count":1,"hashes":[HASH]})
            page = self.cli("exceptions", "list", write=True)
            self.assertEqual(page["pagination"]["total"], count)

    def test_tokens(self):
        self.login(write=True)
        self.cli("tokens", "list", write=True, code=2)
        self.cli("projects", "use", self.c.project, write=True)
        self.c.call("PUT", f"organizations/{self.org}/agent-access", dict(agentWriteEnabled=True))
        args = ["tokens", "create", "--name", "private"]
        self.cli(*args, write=True, code=2)
        self.cli(*args, "--yes", "--expires-in-days", "0", write=True, code=2)
        token = self.cli(*args, "--yes", "--expires-in-days", "1", write=True)
        self.assertEqual(token["scope"], "traceway:read")
        row, = self.cli("tokens", "list", write=True)
        self.assertNotIn("token", row)
        self.assertEqual(row["id"], token["id"])
        self.c.call("GET", "projects", token=token["token"])

    def test_refresh(self):
        profile = self.login()
        req = dict(grant_type="refresh_token",refresh_token=profile["refresh_token"])
        result = self.c.call("POST","auth/token",req)
        self.assertEqual(result["scope"],"traceway:read")
        self.assertNotEqual(result["refresh_token"], req["refresh_token"])
        self.assertEqual(self.c.call("POST","auth/token",req),result)
        self.c.call("POST","auth/logout",req)
        self.c.call("POST","auth/token",dict(req,refresh_token=result["refresh_token"]),status=400)

    def benchmark(self):
        self.login()
        self.cli("projects","use",self.c.project)
        for args in [("version",),("projects","list"),("logs","query","--fields","body")]:
            samples=[]
            for _ in range(33):
                start=time.perf_counter_ns()
                self.cli(*args)
                samples.append((time.perf_counter_ns()-start)/1000)
            print(args, "median/p95 us", statistics.median(samples[3:]), sorted(samples[3:])[28])


if __name__ == "__main__":
    if "--bench" in sys.argv:
        case=Cli("benchmark")
        case.debug()
    else:
        unittest.main(verbosity=2)
