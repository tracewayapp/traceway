"""Every traceway-write command, run by both CLIs against two servers in the same state, prints the same
(cli_contract.py): in table mode (what a terminal shows) and by default (JSON on a pipe), errors included."""
import json
import os
import re
import socket
import sqlite3
import subprocess
import tempfile
import unittest
from contextlib import ExitStack
from pathlib import Path

import cli_contract as contract
import paging
from sdk import rule
from server import REGISTRATION, fresh


def normal(text):
    text = re.sub(r"eyJ[\w.-]+", "JWT", text)
    text = re.sub(r"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", "UUID", text)
    text = re.sub(r"\d{4}-\d\d-\d\dT[0-9:.]+(Z|[+-]\d\d:\d\d)", "TIME", text)
    text = re.sub(r"tw[a-z]_[A-Za-z0-9_-]+", "TOKEN", text)
    text = re.sub(r"\b[wl]_[0-9a-z]{6,}\b", "ID", text)
    text = re.sub(r"127\.0\.0\.1:\d+", "HOST", text)
    return re.sub(r"\b[0-9a-f]{16,32}\b", "HEX", text)


class Side:
    def __init__(self, stack, binary):
        self.proxy = stack.enter_context(socket.socket())
        self.proxy.bind(("127.0.0.1", 0))
        self.c = stack.enter_context(fresh(TWILIO_ACCOUNT_SID="test", TWILIO_AUTH_TOKEN="test",
            TWILIO_FROM_NUMBER="+12025550129", HTTPS_PROXY=f"http://127.0.0.1:{self.proxy.getsockname()[1]}"))
        self.binary = binary
        home = Path(stack.enter_context(tempfile.TemporaryDirectory()))
        self.env = dict(PATH=os.environ["PATH"], HOME=str(home), XDG_STATE_HOME=str(home / "state"),
                        XDG_CONFIG_HOME=str(home / "config"))
        c = self.c
        self.org = c.register()["organizations"][0]["id"]
        c.call("PUT", f"organizations/{self.org}/agent-access", dict(agentWriteEnabled=True))
        paging.setup(c, self.org)
        c.call("POST", "synthetics/checks", dict(name="Seed", checkType="http", config=dict(url="http://127.0.0.1:1/"),
               enabled=False, intervalSeconds=60, timeoutSeconds=1, failureThreshold=1), scoped=True, status=201)
        self.browser = c.call("POST", "projects", dict(name="Browser", framework="react"), scoped=True, status=201)["id"]
        self.run("login", "--url", f"http://127.0.0.1:{c.conn.port}", "--username", REGISTRATION["email"],
                 "--password-stdin", stdin=REGISTRATION["password"] + "\n")
        self.run("projects", "use", c.project)

    def run(self, *args, stdin=""):
        p = subprocess.run([self.binary, *args], env=self.env, input=stdin, text=True, capture_output=True,
                           timeout=20)
        return p.returncode, normal(p.stdout), normal(p.stderr)

    def code(self):
        db = sqlite3.connect(self.c.directory / "traceway.db")
        try:
            body, = db.execute("SELECT message FROM notification_outbox WHERE kind='verification' ORDER BY id DESC"
                               " LIMIT 1").fetchone()
        finally:
            db.close()
        return re.search(r"code is (\d{6})", str(body))[1]


class WriteText(unittest.TestCase):
    def sequence(self, mode):
        out = [] if mode is None else ["--output", mode]
        org = ["--organization"]
        with ExitStack() as stack:
            sides = [Side(stack, os.environ[k]) for k in ("GO_WRITE", "WRITE_CLI")]

            def both(*args, body=None, stdin=None, yes=True):
                extra = []
                if body is not None:
                    extra = ["--file", "-"]
                for side in sides:
                    side.args = [a(side) if callable(a) else a for a in args]
                    side.text = stdin(side) if callable(stdin) else stdin
                    if body is not None:
                        side.text = json.dumps(body(side) if callable(body) else body)
                go, rust = [s.run(*s.args, *extra, *(["--yes"] if yes else []), *out, stdin=s.text or "")
                            for s in sides]
                with self.subTest(mode=mode, args=args):
                    self.assertEqual(contract.run(go, rust), [])

            o = lambda s: str(s.org)
            check = dict(name="API", checkType="http", config=dict(url="http://127.0.0.1:1/"), enabled=False,
                         intervalSeconds=60, timeoutSeconds=1, failureThreshold=1)
            both("pages", "ack", "1")
            both("pages", "resolve", "1", "--archive-issue")
            group = lambda s: s.c.call("POST", "exception-stack-traces", dict(
                fromDate="2000-01-01T00:00:00Z", toDate="2100-01-01T00:00:00Z", includeArchived=True,
                pagination=dict(page=1, pageSize=10)), scoped=True)["data"][0]["exceptionHash"]
            both("exceptions", "unarchive", group)
            both("exceptions", "archive", group)
            both("endpoints", "mark-slow", "GET /orders", "--offset-ms", "200", "--reason", "batch")
            both("endpoints", "mark-slow", "GET /orders", "--offset-ms", "0")
            both("monitors", "create", body=check)
            both("monitors", "update", "2", body=dict(check, name="Renamed"))
            both("monitors", "run", "2")
            both("monitors", "delete", "99")
            channel = dict(name="Owner", channelType="email", config=dict(recipients=["owner@example.com"]))
            both("channels", "create", body=channel)
            both("channels", "update", "2", body=dict(channel, name="Primary"))
            both("channels", "test", "2")
            alert = dict(name="Errors", ruleType="new_error", channelId=2, config={})
            both("alerts", "create", body=alert)
            both("alerts", "update", "2", body=dict(alert, name="New errors"))
            both("alerts", "disable", "2")
            both("alerts", "enable", "2")
            both("alerts", "snooze", "2", "--minutes", "15")
            both("alerts", "snooze", "2", "--minutes", "0")
            both("alerts", "snooze", "2", "--minutes", "-1")
            both("alerts", "delete", "2")
            both("channels", "delete", "2")
            both("contact-methods", "create", body=dict(methodType="email", config=dict(email="owner@example.com")))
            both("contact-methods", "update", "1", body=dict(enabled=True))
            both("contact-methods", "test", "1")
            both("contact-methods", "create", body=dict(methodType="sms", config=dict(phoneNumber="+12025550123")))
            both("contact-methods", "resend-code", "2")
            both("contact-methods", "verify", "2", body=lambda s: dict(code=s.code()))
            both("notification-chains", "replace", body=dict(high=[dict(contactMethodId=1, delayMinutes=0)], low=[]))
            both("notification-chains", "replace", body=dict(high=[], low=[]))
            both("contact-methods", "delete", "2")
            both("contact-methods", "delete", "1")
            both("teams", "create", *org, o, body=dict(name="Initial"))
            both("teams", "update", "1", *org, o, body=dict(name="SRE"))
            both("teams", "set-members", "1", *org, o, body=dict(userIds=[1]))
            both("teams", "set-projects", "1", *org, o, body=lambda s: dict(projectIds=[s.c.project]))
            layer = dict(name="Day", rotationType="daily", rotationStart="2024-01-01", handoffTime="09:00", userIds=[1])
            schedule = dict(name="Initial", teamId=1, timezone="UTC", definition=dict(layers=[layer]))
            both("schedules", "create", *org, o, body=schedule)
            both("schedules", "update", "1", *org, o, body=dict(schedule, name="Primary"))
            both("schedules", "create-override", "1", *org, o, body=dict(
                userId=1, startAt="2026-03-08T14:00:00Z", endAt="2026-03-08T16:00:00Z"))
            both("schedules", "delete-override", "1", "1", *org, o)
            policy = dict(name="Initial", definition=dict(steps=[dict(delayMinutes=2, targets=[dict(type="schedule", id=1)])]))
            both("escalation-policies", "create", *org, o, body=policy)
            both("escalation-policies", "update", "2", *org, o, body=dict(policy, name="Critical"))
            both("escalation-policies", "delete", "2", *org, o)
            sli = dict(sliKind="endpoint", sliConfig=dict(good="availability"), targetPercent=95, windowDays=7)
            both("slos", "create", body=dict(sli, name="Initial"))
            both("slos", "update", "1", body=dict(sli, name="API"))
            both("slos", "delete", "1")
            both("schedules", "delete", "1", *org, o)
            both("teams", "delete", "1", *org, o)
            page = dict(name="Shop", slug="shop", checkIds=[1])
            both("status-pages", "create", *org, o, body=page)
            both("status-pages", "update", "1", *org, o, body=lambda s: dict(page, name="Store", isPublic=True,
                 expectedUpdatedAt=s.c.call("GET", f"organizations/{s.org}/status-pages")["statusPages"][0]["updatedAt"]))
            both("status-pages", "delete", "1", *org, o)
            both("monitors", "delete", "2")
            both("post-mortems", "create", "--title", "Outage", "--tag", "Server", "--content-file", "-",
                 stdin="Draft")
            both("post-mortems", "update", "1", "--title", "Edited")
            both("dashboards", "import", body=dict(name="Imported", widgets=[]))
            board = lambda s: str(s.c.call("GET", "dashboards", scoped=True)["dashboards"][0]["id"])
            both("dashboards", "embed", board, "--tag", "room=A", "--theme", "light")
            both("tokens", "create", "--name", "ci", "--expires-in-days", "1")
            both("tokens", "list", yes=False)
            for side in sides:
                side.run("projects", "use", side.browser)
            both("opamp", "rules", "create", body=dict(rule("stream"), conditions={}))
            updated = lambda s: s.c.call("GET", f"sdk-config/rules?projectId={s.browser}")["data"][0]["updatedAt"]
            both("opamp", "rules", "update", "1", "--expected-updated-at", updated,
                 body=dict(rule("buffer"), conditions={}))
            both("opamp", "rules", "reorder", "1")
            both("opamp", "rules", "delete", "1")

    def test_table(self):
        self.sequence("table")

    def test_default(self):
        self.sequence(None)


if __name__ == "__main__":
    unittest.main()
