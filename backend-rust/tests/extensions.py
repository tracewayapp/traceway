"""An application that extends `traceway_rust` in-process (`examples/ext_example`), compiled into one binary."""
from contextlib import contextmanager
from http.client import HTTPConnection
import json
import os
from pathlib import Path
import secrets
import socket
import subprocess
import tempfile
from threading import Thread
import time
import unittest

from server import AT, Client, iso, logs, metrics, serve

SECOND = dict(email="second@example.com", organizationName="Second")


def until(check, seconds=15):
    stop = time.time() + seconds
    while True:
        value = check()
        if value or time.time() > stop:
            return value
        time.sleep(.1)


@contextmanager
def application(**settings):
    settings = dict(CLOUD_MODE="true", TRUSTED_PROXIES="127.0.0.1", **settings)
    secret = secrets.token_hex(32)
    with tempfile.TemporaryDirectory() as d:
        with serve(os.environ["SERVER"], Path(d), secret, settings=settings) as c:
            yield c


def state(c):
    return c.call("GET", "example/state", token="")


def allow(c, exceptions=True, data=True, replay=True, failing=False):
    c.call("PUT", "example/state", dict(exceptions=exceptions, data=data, replay=replay, failing=failing),
           status=204, token="")


def raw(c, method, target, body=None, headers=None, chunks=None):
    conn = HTTPConnection("127.0.0.1", c.conn.port, timeout=20)
    try:
        if chunks is None:
            conn.request(method, target, body, headers or {})
        else:
            conn.request(method, target, iter(chunks), headers or {}, encode_chunked=True)
        r = conn.getresponse()
        return r.status, r.headers, r.read()
    finally:
        conn.close()


def span(name, kind, key):
    ident = key.encode().hex().ljust(16, "0")[:16]
    method = [dict(key="http.request.method", value=dict(stringValue="GET")),
              dict(key="http.route", value=dict(stringValue=name.split(" ")[-1]))]
    return dict(traceId=ident * 2, spanId=ident, name=name, kind=kind, startTimeUnixNano=str(AT * 10**9),
                endTimeUnixNano=str(AT * 10**9 + 10**7), attributes=method if kind == 2 else [])


class Extensions(unittest.TestCase):
    maxDiff = None

    def test_requests(self):
        with application() as c:
            bundle = c.register()
            for method, body in [("GET", None), ("POST", b'{"a":1}'), ("PUT", b"x" * 300_000), ("PATCH", b"p"),
                                 ("DELETE", None), ("OPTIONS", None)]:
                status, headers, answer = raw(c, method, "/api/example/echo/a/c?x=1&y=%20z&x=2", body, {
                    "X-Forwarded-For": "203.0.113.9", "Cookie": "tw_ref=abc; other=1", "X-Custom": "kept"})
                answer = json.loads(answer)
                self.assertEqual((status, answer["method"], answer["body"]), (418, method, (body or b"").decode()))
                self.assertEqual(answer["host"], f"127.0.0.1:{c.conn.port}")
                self.assertEqual(answer["ip"], "203.0.113.9")
                self.assertEqual(answer["headers"]["cookie"], ["tw_ref=abc; other=1"])
                self.assertEqual(answer["headers"]["x-custom"], ["kept"])
                self.assertEqual(headers.get_all("Set-Cookie"), ["a=1", "b=2"])
                self.assertEqual(headers["X-Example"], "one")
                self.assertEqual(headers.get_all("X-Frame-Options"), ["DENY"])
                self.assertEqual(headers.get_all("X-Content-Type-Options"), ["nosniff"])
            status, _, answer = raw(c, "POST", "/api/example/echo/", headers={"Transfer-Encoding": "chunked"},
                                    chunks=[b"one ", b"two ", b"three"])
            self.assertEqual((status, json.loads(answer)["body"]), (418, "one two three"))
            status, headers, answer = raw(c, "HEAD", "/api/example/echo/")
            self.assertEqual((status, answer, headers["X-Example"]), (418, b"", "one"))
            status, _, answer = raw(c, "GET", "/api/example/core", headers={"Authorization": "Bearer " + c.token})
            self.assertEqual((status, [p["id"] for p in json.loads(answer)]), (200, [c.project]))
            status, headers, answer = raw(c, "GET", "/api/example/redirect")
            self.assertEqual((status, headers["Location"]), (302, "https://example.com/next?a=b"))
            status, _, answer = raw(c, "GET", "/api/example/large")
            self.assertEqual((status, answer), (200, b"traceway " * 100_000))
            self.assertEqual(c.call("GET", "example/me"), dict(user=bundle["user"]["id"], email="owner@example.com"))
            c.call("GET", "example/me", token="wrong", status=401)
            self.assertEqual(raw(c, "GET", "/api/example/nothing")[0], 404)

    def test_stream(self):
        with application() as c:
            conn = HTTPConnection("127.0.0.1", c.conn.port, timeout=5)
            started = time.time()
            conn.request("GET", "/api/example/stream")
            r = conn.getresponse()
            self.assertEqual(r.headers["Content-Type"], "text/event-stream")
            for i in range(5):
                self.assertEqual((r.readline(), r.readline()), (f"data: {i}\n".encode(), b"\n"))
            self.assertLess(time.time() - started, 3, "events arrive as they are sent")
            r.close()
            conn.close()
            self.assertTrue(until(lambda: "left the stream" in (state(c)["cookies"] or [])),
                            "the stream observes client disconnect")

    def test_limits(self):
        with application() as c:
            bundle = c.register()
            org = bundle["organizations"][0]["id"]
            project = lambda name, status: c.call("POST", "projects", dict(name=name, framework="opentelemetry"), status=status, scoped=True)
            refused = lambda what: dict(error=f"Your plan includes 2 {what}.")
            project("Second", 201)
            self.assertEqual(project("Third", 422), refused("projects"))
            entry = lambda *names: dict(organizationId=org, projects=[dict(name=n, framework="opentelemetry") for n in names])
            c.call("POST", "projects/batch", entry("Orders", "Second"), status=201)
            self.assertEqual(c.call("POST", "projects/batch", entry("Orders", "Fourth"), status=422), refused("projects"))
            invite = lambda email, status: c.call("POST", f"organizations/{org}/invitations", dict(email=email, role="user"), status=status)
            invite("one@example.com", 201)
            self.assertEqual(invite("two@example.com", 422), refused("members"))
            invite("one@example.com", 409)
            check = lambda name, status: c.call("POST", "synthetics/checks", dict(
                name=name, checkType="tcp", enabled=False, intervalSeconds=60, timeoutSeconds=5, failureThreshold=1,
                config=dict(host="example.com", port=443)), status=status, scoped=True)
            check("one", 201)
            check("two", 201)
            self.assertEqual(check("three", 422), refused("monitors"))
            organization = lambda name, status: c.call("POST", "organizations", dict(name=name, timezone="UTC"), status=status)
            organization("Mine too", 201)
            self.assertEqual(organization("Third", 422), refused("organizations"))
            self.assertEqual(len(c.call("GET", "projects")), 2)

    def test_batch_beyond_the_plan(self):
        with application() as c:
            org = c.register()["organizations"][0]["id"]
            batch = lambda *names: dict(organizationId=org, projects=[dict(name=n, framework="opentelemetry") for n in names])
            self.assertEqual(c.call("POST", "projects/batch", batch("Two", "Three"), status=422),
                             dict(error="Your plan includes 2 projects."))
            self.assertEqual([p["name"] for p in c.call("GET", "projects")], ["Orders"])
            c.call("POST", "projects/batch", batch("Orders", "Two"), status=201)

    def test_registration_and_rollback(self):
        with application() as c:
            c.call("POST", "register", {**dict(password="testing-123", name="Owner", timezone="UTC"),
                                        "email": "owner@example.com", "organizationName": "Labs"},
                   status=201, headers={"Cookie": "tw_ref=partner; x=1"})
            st = state(c)
            self.assertEqual(st["created"], ["Labs by owner@example.com"])
            self.assertEqual(st["notes"], 1)
            self.assertIn("tw_ref=partner", st["cookies"][0])
            # A failing post-registration hook rolls back the entire registration transaction.
            allow(c, failing=True)
            c.call("POST", "register", {**dict(password="testing-123", name="Fail", timezone="UTC"),
                                        "email": "fail@example.com", "organizationName": "FailOrg"}, status=500)
            allow(c, failing=False)
            second = Client(c.conn.port)
            second.register(email="fail@example.com", organizationName="FailOrg")
            self.assertEqual(state(c)["notes"], 2)

    def test_a_route_that_waits_holds_up_nobody(self):
        settings = json.loads(os.environ["TEST_DATABASES"])
        sql = "BEGIN; LOCK TABLE example_ext_notes IN ACCESS EXCLUSIVE MODE; SELECT 'locked'; SELECT pg_sleep(4); COMMIT;"
        with application() as c:
            other = subprocess.Popen(
                ["psql", "-qAt", "-h", "127.0.0.1", "-p", settings["POSTGRES_PORT"], "-U", settings["POSTGRES_USERNAME"],
                 "-d", settings["POSTGRES_DATABASE"], "-c", sql],
                env=dict(os.environ, PGPASSWORD=settings["POSTGRES_PASSWORD"]), stdout=subprocess.PIPE)
            self.addCleanup(other.stdout.close)
            self.addCleanup(other.wait, 20)
            time.sleep(1)
            answers = []
            waiting = [Thread(target=lambda: answers.append(raw(c, "GET", "/api/example/state")[0])) for _ in range(16)]
            for thread in waiting:
                thread.start()
            time.sleep(.3)
            for _ in range(8):
                started = time.time()
                self.assertEqual(raw(c, "GET", "/health")[0], 200)
                self.assertLess(time.time()-started, .5)
            self.assertEqual(answers, [], "the requests did not wait")
            for thread in waiting:
                thread.join(20)
            self.assertEqual(answers, [200]*16)

    def test_bootstrap(self):
        with tempfile.TemporaryDirectory() as d:
            config = Path(d) / "bootstrap.yaml"
            config.write_text("""organization: {name: Store}
users:
  - {email: dev@example.com, role: user, password: test-5678}
  - {email: owner@example.com, role: owner, password: testing-123}
projects: [{name: Orders}]
""")
            with application(BOOTSTRAP_FILE=str(config)) as c:
                st = state(c)
                self.assertEqual((st["created"], st["cookies"]), (["Store by owner@example.com"], [""]))
                self.assertEqual(st["notes"], 1)
                c.call("POST", "login", dict(email="owner@example.com", password="testing-123"), token="")

    def test_alerts(self):
        with application() as c:
            bundle = c.register()
            org = bundle["organizations"][0]["id"]
            policy = c.call("POST", f"organizations/{org}/escalation-policies", dict(name="All", definition=dict(
                steps=[dict(targets=[dict(type="user", id=bundle["user"]["id"])], delayMinutes=5)], repeatCount=0)), status=201)
            rules = {}
            for kind, config in [
                ("email", dict(recipients=["sink@example.com"])),
                ("email2", dict(recipients=["sink2@example.com"])),
                ("escalation", dict(policyId=policy["id"])),
            ]:
                channel_type = "email" if kind.startswith("email") else kind
                channel = c.call("POST", "notification-channels", dict(name=kind, channelType=channel_type, config=config), scoped=True, status=201)
                rules[kind] = c.call("POST", "notification-rules", dict(name=kind, ruleType="new_error", config={}, channelId=channel["id"]),
                                     scoped=True, status=201)["id"]
            row = lambda text: dict(stackTrace=text + ": broken\n    main.go:12", recordedAt=iso(AT), attributes={}, isMessage=False)
            c.call("POST", "report", dict(collectionFrames=[dict(stackTraces=[row("OrderError")])]), token=c.ingest)
            alerts = until(lambda: len(state(c)["alerts"] or []) >= 3 and state(c)["alerts"], 20)
            self.assertTrue(alerts, state(c))
            by_rule = {a["RuleID"]: a for a in alerts}
            self.assertEqual(set(by_rule), set(rules.values()))
            issue = c.call("POST", "exception-stack-traces", dict(fromDate=iso(AT - 60), toDate=iso(AT + 60), orderBy="last_seen",
                           pagination=dict(page=1, pageSize=5)), scoped=True)["data"][0]["exceptionHash"]
            for kind, delivery in [("email", r"^delivery-[1-9]\d*$"), ("email2", r"^delivery-[1-9]\d*$"), ("escalation", r"^page-[1-9]\d*$")]:
                alert = by_rule[rules[kind]]
                self.assertEqual((alert["ProjectID"], alert["RuleType"], alert["IssueHash"]), (c.project, "new_error", issue))
                self.assertRegex(alert["DeliveryID"], delivery)
                self.assertIn("OrderError", alert["Subject"] + alert["Body"])
            self.assertNotEqual(by_rule[rules["email"]]["DeliveryID"], by_rule[rules["email2"]]["DeliveryID"])

    def test_a_failing_alert_hook_keeps_the_alert(self):
        with application() as c:
            c.register()
            channel = c.call("POST", "notification-channels", dict(name="mail", channelType="email",
                             config=dict(recipients=["sink@example.com"])), scoped=True, status=201)
            c.call("POST", "notification-rules", dict(name="new", ruleType="new_error", config={}, channelId=channel["id"]),
                   scoped=True, status=201)
            notes = state(c)["notes"]
            history = lambda: [f["subject"] for f in c.call("POST", "notification-history", dict(pagination=dict(page=1, pageSize=20)), scoped=True)["data"]]
            for i, name in enumerate(("HookPanic", "HookFailure", "OrderError")):
                row = dict(stackTrace=f"{name}: broken\n    main.go:{12 + i}", recordedAt=iso(AT), attributes={}, isMessage=False)
                c.call("POST", "report", dict(collectionFrames=[dict(stackTraces=[row])]), token=c.ingest)
                self.assertTrue(until(lambda: any(name in s for s in history()), 30), (name, history()))
            self.assertEqual(state(c)["notes"], notes, "a failed hook leaves nothing behind")
            self.assertEqual(len(state(c)["alerts"]), 1)

    def test_a_careless_hook_never_loses_an_account_that_was_answered(self):
        with application() as c:
            account = dict(email="careless@example.com", password="testing-123")
            body = dict(account, name="Owner", organizationName="Careless", timezone="UTC", projectName="Orders",
                        framework="opentelemetry")
            status = raw(c, "POST", "/api/register", json.dumps(body), {"Content-Type": "application/json"})[0]
            self.assertIn(status, (201, 500))
            c.call("POST", "login", account, status=200 if status == 201 else 401, token="")

    def test_a_handler_goes_on_when_its_client_hangs_up(self):
        with application() as c:
            with socket.create_connection(("127.0.0.1", c.conn.port)) as client:
                client.sendall(b"POST /api/example/slow HTTP/1.1\r\nHost: x\r\nContent-Length: 0\r\n\r\n")
                time.sleep(.05)
            self.assertTrue(until(lambda: "slow" in state(c)["created"], 5))

    def test_agents(self):
        with application() as c:
            org = c.register()["organizations"][0]["id"]
            read = c.call("POST", "personal-access-tokens", dict(name="read"), status=201)["token"]
            write = c.call("POST", "personal-access-tokens", dict(name="write", scope="write", expiresInDays=1), status=201)["token"]
            dashboard = dict(error="This endpoint is not available to personal access tokens, the CLI, or MCP clients. Use the Traceway dashboard.")
            for token in (read, write):
                self.assertEqual(c.call("GET", "example/me", token=token, status=403), dashboard)
                c.call("GET", f"organizations/{org}/sre/status", token=token)
            switch = f"organizations/{org}/sre/switch?projectId="
            other = f"organizations/{org + 1}/sre/switch?projectId={c.project}"
            self.assertIn("read-only", c.call("POST", switch + c.project, token=read, status=403)["error"])
            self.assertEqual(c.last_headers["WWW-Authenticate"], 'Bearer error="insufficient_scope", scope="traceway:write"')
            for project in ("", "zz", "00000000-0000-0000-0000-000000000000"):
                self.assertEqual(c.call("POST", switch + project, token=write, status=400), dict(error="projectId is required"))
            unknown = "11111111-1111-1111-1111-111111111111"
            self.assertEqual(c.call("POST", switch + unknown, token=write, status=403), dict(error="You do not have access to this project"))
            activity = lambda: c.call("GET", f"organizations/{org}/agent-activity")["data"]
            self.assertFalse(activity())
            c.call("POST", other, token=write, status=403)
            self.assertIn("turned off", c.call("POST", switch + c.project, token=write, status=403)["error"])
            c.call("PUT", f"organizations/{org}/agent-access", dict(agentWriteEnabled=True))
            c.call("POST", switch + c.project, token=write, status=409)
            c.call("POST", switch + c.project, status=409)
            route = "/api/organizations/:organizationId/sre/switch"
            self.assertEqual([(a["route"], a["statusCode"]) for a in activity()], [(route, 409), (route, 403), (route, 403)])

    def test_usage_and_permissions(self):
        with application() as c:
            c.register()
            sizes = 0
            def upload(name, body):
                nonlocal sizes
                body = json.dumps(body).encode()
                sizes += len(body)
                c.call("POST", "otel/v1/" + name, body, token=c.ingest)
            upload("logs", logs(5))
            upload("metrics", metrics())
            spans = [span("GET /orders", 2, "one"), span("GET /orders", 2, "two"), span("work", 5, "three"), span("inner", 1, "four")]
            stack = "OrderError: broken\n    main.go:12"
            spans[0]["events"] = [dict(name="exception", timeUnixNano=str(AT * 10**9), attributes=[
                dict(key="exception.type", value=dict(stringValue="OrderError")),
                dict(key="exception.stacktrace", value=dict(stringValue=stack))])]
            trace = lambda spans: dict(resourceSpans=[dict(resource=dict(attributes=[
                dict(key="service.name", value=dict(stringValue="orders")),
                dict(key="service.version", value=dict(stringValue="1.2.3"))]), scopeSpans=[dict(spans=spans)])])
            upload("traces", trace(spans))
            usage = state(c)["usage"][c.project]
            self.assertEqual((usage["EndpointCount"], usage["TaskCount"], usage["ErrorCount"], usage["RecordingCount"]), (2, 1, 1, 0))
            self.assertEqual(usage["TelemetryBytes"], sizes)
            # Turning off permissions blocks ingest immediately (in-process, zero lag).
            allow(c, exceptions=False, data=False, replay=False)
            c.call("POST", "otel/v1/logs", logs(2), token=c.ingest)
            self.assertEqual(state(c)["usage"][c.project]["TelemetryBytes"], sizes)

    def test_mcp_tools_of_the_application(self):
        with application(APP_BASE_URL="https://cloud.tracewayapp.com") as c:
            org = c.register()["organizations"][0]["id"]
            headers = {"Content-Type": "application/json", "Accept": "application/json, text/event-stream",
                       "Authorization": "Bearer " + c.token}
            def send(method, params):
                status, answer, body = raw(c, "POST", "/mcp", json.dumps(dict(jsonrpc="2.0", id=1, method=method, params=params)), headers)
                self.assertEqual(status, 200, body)
                headers.setdefault("Mcp-Session-Id", answer["Mcp-Session-Id"])
                return json.loads(body.decode().split("data: ", 1)[1])["result"]
            send("initialize", dict(protocolVersion="2025-11-25", capabilities={}, clientInfo=dict(name="test", version="1")))
            raw(c, "POST", "/mcp", json.dumps(dict(jsonrpc="2.0", method="notifications/initialized")), headers)
            listed = [tool["name"] for tool in send("tools/list", {})["tools"]]
            self.assertIn("get_ai_sre", listed)
            answer = send("tools/call", dict(name="get_ai_sre", arguments=dict(project_id=c.project)))
            self.assertFalse(answer.get("isError"), answer)
            found = json.loads(answer["content"][0]["text"])
            self.assertEqual((found["state"], found["slackChannel"]), ("on", f"#{org}"))


if __name__ == "__main__":
    unittest.main()
