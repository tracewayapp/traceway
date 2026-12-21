"""An application that extends the Go backend (backend/app/companion/example) next to this server.

COMPANION is its binary, run as the companion of SERVER. Without COMPANION, SERVER is the application
itself with the Go backend inside, and the same expectations hold.
"""
from contextlib import ExitStack, contextmanager
from http.client import HTTPConnection
import json
import os
from pathlib import Path
import secrets
import socket
import subprocess
import sys
import tempfile
import time
import unittest

from server import AT, Client, iso, logs, serve

COMPANION = os.getenv("COMPANION")
SECOND = dict(email="second@example.com", organizationName="Second")


def until(check, seconds=15):
    stop = time.time() + seconds
    while True:
        value = check()
        if value or time.time() > stop:
            return value
        time.sleep(.1)


@contextmanager
def companion(directory, secret, port, settings):
    env = dict(PATH=os.environ["PATH"], JWT_SECRET=secret, TRACEWAY_COMPANION_ADDR=f"127.0.0.1:{port}",
               **json.loads(os.environ["TEST_DATABASES"]), **settings)
    with tempfile.TemporaryFile() as output:
        p = subprocess.Popen([str(Path(COMPANION).resolve())], env=env, cwd=directory, stdout=output,
                             stderr=subprocess.STDOUT)
        try:
            def healthy():
                if p.poll() is not None:
                    output.seek(0)
                    raise RuntimeError(output.read()[-1500:])
                try:
                    with socket.create_connection(("127.0.0.1", port), timeout=1):
                        return True
                except OSError:
                    return False
            if not until(healthy, 120):
                raise TimeoutError("companion did not start")
            yield p
        finally:
            if os.getenv("SHOW_TEST_LOGS"):
                output.seek(0)
                print(output.read()[-3000:].decode(errors="replace"), file=sys.stderr)
            if p.poll() is None:
                p.terminate()
                try:
                    p.wait(timeout=30)
                except subprocess.TimeoutExpired:
                    p.kill()
                    p.wait()


@contextmanager
def application(**settings):
    settings = dict(CLOUD_MODE="true", TRUSTED_PROXIES="127.0.0.1", **settings)
    secret = secrets.token_hex(32)
    with tempfile.TemporaryDirectory() as d:
        if not COMPANION:
            with serve(os.environ["SERVER"], Path(d), secret, settings=settings) as c:
                yield c
            return
        with socket.socket() as sock:
            sock.bind(("127.0.0.1", 0))
            port = sock.getsockname()[1]
        with ExitStack() as running:
            start = lambda: running.enter_context(companion(d, secret, port, settings))
            process = start()
            with serve(os.environ["SERVER"], Path(d), secret,
                       settings=dict(settings, TRACEWAY_COMPANION_URL=f"http://127.0.0.1:{port}")) as c:
                c.companion, c.restart = process, start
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


class Companion(unittest.TestCase):
    maxDiff = None

    def test_requests(self):
        with application() as c:
            bundle = c.register()
            for method, body in [("GET", None), ("POST", b'{"a":1}'), ("PUT", b"x" * 300_000), ("PATCH", b"p"),
                                 ("DELETE", None), ("OPTIONS", None)]:
                status, headers, answer = raw(c, method, "/api/example/echo/a%2Fb/c?x=1&y=%20z&x=2", body, {
                    "X-Forwarded-For": "203.0.113.9", "Cookie": "tw_ref=abc; other=1", "X-Custom": "kept",
                    "Connection": "keep-alive, X-Once", "X-Once": "1"})
                answer = json.loads(answer)
                self.assertEqual((status, answer["method"], answer["body"]), (418, method, (body or b"").decode()))
                self.assertEqual(answer["uri"], "/api/example/echo/a%2Fb/c?x=1&y=%20z&x=2")
                self.assertEqual(answer["host"], f"127.0.0.1:{c.conn.port}")
                self.assertEqual(answer["ip"], "203.0.113.9")
                self.assertEqual(answer["headers"]["Cookie"], ["tw_ref=abc; other=1"])
                self.assertEqual(answer["headers"]["X-Custom"], ["kept"])
                self.assertEqual(headers.get_all("Set-Cookie"), ["a=1", "b=2"])
                self.assertEqual((headers["X-Example"], headers["Content-Type"]), ("one", "application/json; charset=utf-8"))
                self.assertEqual(headers.get_all("X-Frame-Options"), ["DENY"])
                self.assertEqual(headers.get_all("X-Content-Type-Options"), ["nosniff"])
            status, _, answer = raw(c, "POST", "/api/example/echo/", headers={"Transfer-Encoding": "chunked"},
                                    chunks=[b"one ", b"two ", b"three"])
            self.assertEqual((status, json.loads(answer)["body"]), (418, "one two three"))
            status, headers, answer = raw(c, "HEAD", "/api/example/echo/")
            self.assertEqual((status, answer, headers["X-Example"]), (418, b"", "one"))
            status, headers, answer = raw(c, "GET", "/api/example/redirect")
            self.assertEqual((status, headers["Location"]), (302, "https://example.com/next?a=b"))
            status, _, answer = raw(c, "GET", "/api/example/large")
            self.assertEqual((status, answer), (200, b"traceway " * 100_000))
            # The core's own credentials work on the application's routes.
            self.assertEqual(c.call("GET", "example/me"), dict(user=bundle["user"]["id"]))
            c.call("GET", "example/me", token="wrong", status=401)
            status, _, answer = raw(c, "GET", "/api/example/echo/a%23b%3F?q=%23#x")
            self.assertEqual(json.loads(answer)["uri"].replace("#", "%23"), "/api/example/echo/a%23b%3F?q=%23%23x")
            for path in ["/api/example/nothing", "/api/nothing", "/api/example/../example/state",
                         "/api/%2e%2e/internal/permissions?organizationId=1"]:
                self.assertIn(raw(c, "GET", path)[0], (301, 307, 404), path)
            for method, path in [("POST", "/internal/limits"), ("GET", "/internal/permissions?organizationId=1")]:
                status, _, answer = raw(c, method, path)
                self.assertNotIn(b"exceptions", answer)
                self.assertNotIn(b"message", answer)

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
                            "the application hears that the client left")

    def test_limits(self):
        with application() as c:
            bundle = c.register()
            org = bundle["organizations"][0]["id"]
            project = lambda name, status: c.call("POST", "projects", dict(name=name, framework="opentelemetry"), status=status, scoped=True)
            refused = lambda what: dict(error=f"Your plan includes 2 {what}.")
            project("Second", 201)
            self.assertEqual(project("Third", 422), refused("projects"))
            entry = lambda *names: dict(organizationId=org, projects=[dict(name=n, framework="opentelemetry") for n in names])
            # A batch that names projects there are creates nothing.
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

    def test_registration(self):
        with application() as c:
            c.call("POST", "register", {**dict(password="testing-123", name="Owner", timezone="UTC"),
                                        "email": "owner@example.com", "organizationName": "Labs"},
                   status=201, headers={"Cookie": "tw_ref=partner; x=1"})
            self.assertEqual(until(lambda: state(c)["created"]), ["Labs by owner@example.com"])
            self.assertIn("tw_ref=partner", state(c)["cookies"][0])
            # Cloud mode takes a second organization.
            second = Client(c.conn.port)
            second.register(**SECOND)
            self.assertTrue(until(lambda: "Second by second@example.com" in state(c)["created"]))
            second.call("POST", "organizations", dict(name="Third", timezone="UTC"), status=201)
            self.assertTrue(until(lambda: "Third by second@example.com" in state(c)["created"]))
            c.call("POST", "register", dict(password="testing-123", name="Owner", timezone="UTC", email="owner@example.com",
                                            organizationName="Again"), status=409)
            time.sleep(1.5)
            self.assertEqual(len(state(c)["created"]), 3, "each hook runs once")

    def test_alerts(self):
        with application() as c:
            bundle = c.register()
            org = bundle["organizations"][0]["id"]
            policy = c.call("POST", f"organizations/{org}/escalation-policies", dict(name="All", definition=dict(
                steps=[dict(targets=[dict(type="user", id=bundle["user"]["id"])], delayMinutes=5)], repeatCount=0)), status=201)
            rules = {}
            for kind, config in [("email", dict(recipients=["sink@example.com"])), ("escalation", dict(policyId=policy["id"]))]:
                channel = c.call("POST", "notification-channels", dict(name=kind, channelType=kind, config=config), scoped=True, status=201)
                rules[kind] = c.call("POST", "notification-rules", dict(name=kind, ruleType="new_error", config={}, channelId=channel["id"]),
                                     scoped=True, status=201)["id"]
            row = lambda text: dict(stackTrace=text + ": broken\n    main.go:12", recordedAt=iso(AT), attributes={}, isMessage=False)
            c.call("POST", "report", dict(collectionFrames=[dict(stackTraces=[row("OrderError")])]), token=c.ingest)
            alerts = until(lambda: len(state(c)["alerts"] or []) >= 2 and state(c)["alerts"], 20)
            self.assertTrue(alerts, state(c))
            by_rule = {a["RuleID"]: a for a in alerts}
            self.assertEqual(set(by_rule), set(rules.values()))
            issue = c.call("POST", "exception-stack-traces", dict(fromDate=iso(AT - 60), toDate=iso(AT + 60), orderBy="last_seen",
                           pagination=dict(page=1, pageSize=5)), scoped=True)["data"][0]["exceptionHash"]
            for kind, delivery in [("email", r"^delivery-\d+$"), ("escalation", r"^page-\d+$")]:
                alert = by_rule[rules[kind]]
                self.assertEqual((alert["ProjectID"], alert["RuleType"], alert["IssueHash"]), (c.project, "new_error", issue))
                self.assertRegex(alert["DeliveryID"], delivery)
                self.assertIn("OrderError", alert["Subject"] + alert["Body"])
            self.assertEqual(len(state(c)["alerts"]), 2)

    @unittest.skipUnless(COMPANION, "the Go backend refuses the registration instead")
    def test_failing_hook_runs_again(self):
        with application() as c:
            allow(c, failing=True)
            c.register()
            time.sleep(2.5)
            self.assertEqual(state(c)["created"], None)
            allow(c)
            self.assertEqual(until(lambda: state(c)["created"], 30), ["Labs by owner@example.com"])

    @unittest.skipUnless(COMPANION, "there is one process")
    def test_companion_down(self):
        with application() as c:
            c.register()
            self.assertTrue(until(lambda: state(c)["created"]))
            c.companion.terminate()
            c.companion.wait(timeout=30)
            # The core goes on, what the application decides or serves does not.
            for method, path, body in [("GET", "example/state", None), ("POST", "example/echo/", b"{}")]:
                answer = c.call(method, path, body, status=503, token="")
                self.assertIn("briefly unavailable", answer["error"])
            c.call("POST", "projects", dict(name="Second", framework="opentelemetry"), status=503, scoped=True)
            c.call("POST", "otel/v1/logs", logs(5), token=c.ingest)
            self.assertEqual(len(c.query()["data"]), 5)
            second = Client(c.conn.port)
            second.register(**SECOND)
            self.assertEqual(len(second.call("GET", "projects")), 1)
            c.restart()
            self.assertEqual(until(lambda: state(c)["created"]), ["Second by second@example.com"])
            c.call("POST", "projects", dict(name="Second", framework="opentelemetry"), status=201, scoped=True)


if __name__ == "__main__":
    unittest.main()
