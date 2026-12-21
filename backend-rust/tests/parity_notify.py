"""Notification, alerting and on-call behaviour that Go main and the Rust server must share."""
from contextlib import closing, contextmanager
from http.server import BaseHTTPRequestHandler, HTTPServer
import json
import os
from pathlib import Path
import queue
import secrets
import sqlite3
import tempfile
import threading
import time
import unittest
from uuid import uuid4

from server import PAGE, fresh, iso, serve


class Receiver(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_POST(self):
        body = self.rfile.read(int(self.headers["Content-Length"]))
        self.server.messages.put((self.path, json.loads(body)))
        hop = self.server.redirects.get(self.path)
        if hop:
            self.send_response(hop[0])
            self.send_header("Location", hop[1])
        else:
            self.send_response(200)
        self.end_headers()


class Notify(unittest.TestCase):
    def setUp(self):
        self.target = self.enterContext(HTTPServer(("127.0.0.1", 0), Receiver))
        self.target.messages = queue.Queue()
        self.target.redirects = {}
        threading.Thread(target=self.target.serve_forever, args=(.01,), daemon=True).start()
        self.addCleanup(self.target.shutdown)
        self.url = f"http://127.0.0.1:{self.target.server_port}"

    def start(self, **settings):
        self.c = self.enterContext(fresh(**settings))
        self.org = self.c.register()["organizations"][0]["id"]

    def api(self, path, body=None, method=None, status=200):
        return self.c.call(method or ("GET" if body is None else "POST"), path, body, status=status, scoped=True)

    def channel(self, **cfg):
        cfg = dict(url=self.url + "/hook", **cfg)
        return self.api("notification-channels", dict(name="Sink", channelType="webhook", config=cfg), status=201)

    def rule(self, kind, channel, **cfg):
        return self.api("notification-rules", dict(name=kind, ruleType=kind, channelId=channel, config=cfg), status=201)

    def received(self, timeout=15):
        try:
            return self.target.messages.get(timeout=timeout)[1]
        except queue.Empty:
            self.fail("no notification arrived")

    def quiet(self, seconds):
        try:
            path, msg = self.target.messages.get(timeout=seconds)
        except queue.Empty:
            return
        self.fail(f"unexpected notification {msg['subject']!r}")

    def report(self, traces=(), **frame):
        self.c.call("POST", "report", dict(collectionFrames=[dict(traces=list(traces), **frame)]), token=self.c.ingest)

    def requests(self, endpoint, n, status, at):
        return [dict(id=str(uuid4()), endpoint=endpoint, duration=20_000_000, statusCode=status,
                     recordedAt=iso(at), isTask=False) for _ in range(n)]

    def test_webhook_redirects(self):
        self.start()
        self.target.redirects = {"/hook": (302, "/done")}
        channel = self.channel()
        self.assertEqual(self.api(f"notification-channels/{channel['id']}/test", {}), dict(success=True))
        self.target.redirects = {"/hook": (307, "/moved"), "/moved": (308, "/final")}
        self.assertEqual(self.api(f"notification-channels/{channel['id']}/test", {}), dict(success=True))
        paths = [self.target.messages.get(timeout=5)[0] for _ in range(4)]
        self.assertEqual(paths, ["/hook", "/hook", "/moved", "/final"])
        self.target.redirects = {"/hook": (301, "/hook")}
        error = self.api(f"notification-channels/{channel['id']}/test", {}, status=422)["error"]
        self.assertIn("redirected more than 3 times", error)

    def test_private_slack_contact(self):
        self.start()
        slack = dict(methodType="slack", config=dict(webhookUrl="http://127.0.0.1:9/hook"))
        error = self.api("contact-methods", slack, status=422)["error"]
        self.assertEqual(error, "The URL must point at a public address.")
        email = self.api("contact-methods", dict(methodType="email", config={}), status=201)
        self.api(f"contact-methods/{email['id']}", slack, "PUT", status=422)
        self.api(f"contact-methods/{email['id']}", dict(enabled=False), "PUT")
        # Project webhook channels are deliberately not guarded.
        self.channel()

    def test_private_slack_contact_allowed(self):
        self.start(ALLOW_PRIVATE_NOTIFICATION_TARGETS="true")
        slack = dict(methodType="slack", config=dict(webhookUrl="http://127.0.0.1:9/hook"))
        self.api("contact-methods", slack, status=201)

    def test_alert_email_window(self):
        self.start(EMAIL_PREVIEW_ENABLED="true")
        html = self.c.call("GET", "email-preview/alert")
        self.assertIn(b"last 15 minutes", html)

    def test_endpoint_error_rate_matches_exactly(self):
        self.start(NOTIFICATION_POLL_SECONDS="5")
        channel = self.channel()["id"]
        self.rule("endpoint_error_rate", channel, endpoint="*", thresholdPercent=50, minRequests=1)
        self.report(self.requests("GET /", 3, 500, time.time() - 1))
        self.rule("endpoint_error_rate", channel, endpoint="GET /", thresholdPercent=50, minRequests=1)
        msg = self.received()
        self.assertEqual(msg["subject"], "[Orders] GET / error rate 100.0%")
        self.assertEqual(msg["body"], "The endpoint GET / has an error rate of 100.0% (threshold: 50.0%).")
        self.assertEqual(msg["severity"], "critical")
        self.quiet(7)

    def test_impact_alerts_on_entering_the_level(self):
        self.start(NOTIFICATION_POLL_SECONDS="5")
        channel = self.channel()["id"]
        # Three hours old: outside an hour, inside the rules' 24 hour window.
        self.report(self.requests("GET /old", 60, 500, time.time() - 3 * 3600))
        self.rule("impact_score_critical", channel, minRequests=50)
        self.quiet(8)
        self.report(self.requests("GET /new", 60, 500, time.time() - 2 * 3600))
        # A project's impact read is reused for 30 seconds.
        msg = self.received(45)
        self.assertEqual(msg["subject"], "[Orders] Endpoint GET /new impact became critical")
        self.assertEqual(msg["body"], "The endpoint GET /new has become critical (impact score: 1.00). "
                                      "Reason: 100% of requests are slow or failing")
        self.assertEqual(msg["severity"], "critical")
        self.quiet(7)

    def test_impact_reads_the_slowest_request(self):
        self.start(NOTIFICATION_POLL_SECONDS="5")
        self.rule("impact_score_critical", self.channel()["id"], minRequests=50)
        self.quiet(7)
        traces = self.requests("GET /tail", 50, 200, time.time() - 600)
        traces[0]["duration"] = 30_000_000_000
        self.report(traces)
        # One in fifty is past the 99th percentile where the store interpolates; SQLite takes the value below it.
        if os.getenv("TEST_TELEMETRY") == "duckdb" or "postgres" in os.getenv("TEST_DATABASES", ""):
            self.assertEqual(self.received(45)["subject"], "[Orders] Endpoint GET /tail impact became critical")
        else:
            self.quiet(40)

    def test_cooldown_survives_restart(self):
        directory = Path(self.enterContext(tempfile.TemporaryDirectory()))
        secret = secrets.token_hex(32)
        settings = dict(NOTIFICATION_POLL_SECONDS="5")
        with serve(os.environ["SERVER"], directory, secret, settings=settings) as c:
            self.c = c
            c.register()
            self.rule("error_count_threshold", self.channel()["id"], thresholdCount=0)
            msg = self.received()
            self.assertEqual(msg["subject"], "[Orders] 0 errors in last hour")
            self.assertEqual(msg["body"], "There have been 0 errors in the last hour (threshold: 0).")
            for _ in range(100):
                if self.api("notification-history", dict(PAGE))["data"]:
                    break
                time.sleep(.1)
        with serve(os.environ["SERVER"], directory, secret, settings=settings) as c:
            self.quiet(9)

    def escalation(self, steps, **rule):
        self.api(f"organizations/{self.org}/escalation-policies", dict(name="Night", definition=dict(steps=steps)), status=201)
        page = self.api("notification-channels", dict(name="Pager", channelType="escalation", config=dict(policyId=1)), status=201)
        self.api("notification-rules", dict(name="Errors", ruleType="new_error", channelId=page["id"], config={}, **rule), status=201)
        return page

    def fail_in_span(self):
        import traces
        data = traces.batch()
        span = data["resourceSpans"][0]["scopeSpans"][0]["spans"][0]
        span["startTimeUnixNano"] = str(int(time.time() - 5) * 10**9)
        span["endTimeUnixNano"] = str(int(time.time() - 4) * 10**9)
        attrs = [dict(key="exception.type", value=dict(stringValue="OrderError")),
                 dict(key="exception.message", value=dict(stringValue="failure"))]
        span["events"] = [dict(name="exception", timeUnixNano=span["startTimeUnixNano"], attributes=attrs)]
        data["resourceSpans"][0]["scopeSpans"][0]["spans"] = [span]
        self.c.call("POST", "otel/v1/traces", data, token=self.c.ingest)

    def test_page_to_channel(self):
        self.start()
        sink = self.channel()
        self.escalation([dict(delayMinutes=5, targets=[dict(type="channel", id=sink["id"])])])
        self.fail_in_span()
        msg = self.received()
        link = f"/on-call?page=1&projectId={self.c.project}"
        self.assertEqual(msg["subject"], "[Page] [Orders] New error: OrderError")
        self.assertTrue(msg["url"].endswith(link), msg["url"])
        self.assertTrue(msg["body"].endswith("\n\nAcknowledge this page: " + msg["url"]), msg["body"])
        self.assertIn("\nEndpoint: GET /items\n", msg["body"])
        self.assertEqual(msg["severity"], "critical")
        detail = self.api("pages/1")
        self.assertEqual([(n["methodType"], n["targetDesc"]) for n in detail["notifications"]],
                         [("channel", "Channel: Sink")])
        history = self.api("notification-history", dict(PAGE))["data"]
        self.assertEqual([(h["ruleType"], h["channelType"], h["status"]) for h in history],
                         [("new_error", "escalation", "sent")])

    def test_missing_policy_is_recorded(self):
        self.start()
        page = self.escalation([dict(delayMinutes=5, targets=[dict(type="user", id=1)])])
        with closing(sqlite3.connect(self.c.directory / "traceway.db")) as db, db:
            db.execute("UPDATE notification_channels SET config=CAST('{\"policyId\":999}' AS BLOB) WHERE id=?", (page["id"],))
        self.fail_in_span()
        for _ in range(100):
            history = self.api("notification-history", dict(PAGE))["data"]
            if history:
                break
            time.sleep(.1)
        self.assertEqual([(h["status"], h["errorMessage"]) for h in history],
                         [("failed", "escalation policy 999 not found")])
        self.assertEqual(self.api("pages/open-count")["count"], 0)

    def test_unusable_schedule_still_pages(self):
        self.start()
        root = f"organizations/{self.org}/"
        self.api(root + "teams", dict(name="Core", memberUserIds=[1], projectIds=[self.c.project]), status=201)
        layer = dict(name="Day", rotationType="daily", rotationStart="2024-01-01", handoffTime="09:00", userIds=[1])
        local = self.api(root + "schedules", dict(name="Here", teamId=1, timezone="Local", definition=dict(layers=[layer])), status=201)
        self.assertEqual(local["timezone"] if "timezone" in local else local["schedule"]["timezone"], "Local")
        schedule = self.api(root + "schedules", dict(name="Core", teamId=1, timezone="UTC", definition=dict(layers=[layer])), status=201)
        sid = schedule["id"] if "id" in schedule else schedule["schedule"]["id"]
        with closing(sqlite3.connect(self.c.directory / "traceway.db")) as db, db:
            db.execute("UPDATE oncall_schedules SET timezone='Nowhere/Zone' WHERE id=?", (sid,))
        self.escalation([dict(delayMinutes=5, targets=[dict(type="schedule", id=sid)])])
        self.fail_in_span()
        for _ in range(150):
            notifications = self.api("pages/1")["notifications"] if self.api("pages/open-count")["count"] else []
            if notifications:
                break
            time.sleep(.1)
        self.assertEqual([(n["userId"], n["methodType"]) for n in notifications], [(1, "email")])


if __name__ == "__main__":
    unittest.main()
