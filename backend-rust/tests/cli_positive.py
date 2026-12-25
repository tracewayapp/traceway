"""Count successful CLI workflows by command path without recording arguments or credentials."""
import json
import os
from pathlib import Path
import re
import socket
import sqlite3
import tempfile
import unittest
from unittest.mock import patch

import cli
import mcp
from ai import payload
from cli_commands import commands
from server import PAGE, WINDOW


def catalog(binary):
    with tempfile.TemporaryDirectory() as home:
        return commands(Path(binary).resolve(), home)


class Workflows(cli.Cli):
    def cli(self, *args, write=False, code=0, stdin=""):
        edit = write or self.write_only
        result = super().cli(*args, write=edit, code=code, stdin=stdin)
        if not code:
            for path in self.paths[edit]:
                parts = path.split()
                if list(args[:len(parts)]) == parts:
                    self.used[edit].add(path)
        return result

    def login(self, write=False):
        return super().login(write or self.write_only)

    def test_setup(self):
        env = {"CLI": os.environ["WRITE_CLI"]} if self.write_only else {}
        with patch.dict(os.environ, env):
            super().test_setup()
        self.used[self.write_only].add("setup apply")

    def test_extra(self):
        self.c.call("PUT", f"organizations/{self.org}/agent-access", dict(agentWriteEnabled=True))
        self.c.call("POST", "otel/v1/traces", payload(), token=self.c.ingest)
        item = self.c.call("POST", "ai-traces/trace?traceName=assistant", dict(WINDOW, **PAGE), scoped=True)["data"][0]
        self.login()
        self.cli("profiles", "use", "default")
        self.cli("projects", "use", self.c.project)
        self.assertIn("temp", str(self.cli("metrics", "discover")))
        self.assertIn("assistant", str(self.cli("ai-traces", "show", item["id"], "--recorded-at", item["recordedAt"])))
        for resource, body in [
            ("contact-methods", dict(methodType="email", config=dict(email="owner@example.com"))),
            ("teams", dict(name="Support")),
            ("escalation-policies", dict(name="Critical", definition=dict(steps=[]))),
            ("schedules", dict(name="Day", teamId=1, timezone="UTC", definition=dict(layers=[]))),
            ("notification-history", PAGE),
        ]:
            action = "list" if resource == "notification-history" else "create"
            org = ["--organization", str(self.org)] if resource in ("teams", "schedules", "escalation-policies") else []
            valid = self.cli(resource, "validate", action, *org, "--file", "-", stdin=json.dumps(body))
            self.assertTrue(valid["valid"])
        browser = self.c.call("POST", "projects", dict(name="Browser", framework="react"), scoped=True, status=201)
        self.cli("projects", "use", browser["id"])
        self.assertEqual(self.cli("opamp", "rules", "list")["data"], [])
        self.assertEqual(self.cli("opamp", "preview", "--file", "-", stdin='{"attributes":{}}')["settings"]["schemaVersion"], 1)

    def test_delivery(self):
        proxy = self.enterContext(socket.socket())
        proxy.bind(("127.0.0.1", 0))
        c = self.enterContext(cli.fresh(TWILIO_ACCOUNT_SID="test", TWILIO_AUTH_TOKEN="test",
            TWILIO_FROM_NUMBER="+12025550129", HTTPS_PROXY=f"http://127.0.0.1:{proxy.getsockname()[1]}"))
        self.org = c.register()["organizations"][0]["id"]
        self.c = c
        c.call("PUT", f"organizations/{self.org}/agent-access", dict(agentWriteEnabled=True))
        self.login(True)
        self.cli("projects", "use", c.project, write=True)

        def edit(*args, body=None):
            data = ["--file", "-"] if body else []
            return self.cli(*args, *data, "--yes", write=True, stdin=json.dumps(body) if body else "")

        email = dict(email="owner@example.com")
        edit("contact-methods", "create", body=dict(methodType="email", config=email))
        edit("contact-methods", "test", "1")
        edit("contact-methods", "create", body=dict(methodType="sms", config=dict(phoneNumber="+12025550123")))
        edit("contact-methods", "resend-code", "2")
        db = sqlite3.connect(c.directory / "traceway.db")
        self.addCleanup(db.close)
        body, = db.execute("SELECT message FROM notification_outbox WHERE kind='verification' ORDER BY id DESC LIMIT 1").fetchone()
        code = re.search(r"code is (\d{6})", str(body))[1]
        edit("contact-methods", "verify", "2", body=dict(code=code))
        channel = dict(name="Owner", channelType="email", config=dict(recipients=["owner@example.com"]))
        edit("channels", "create", body=channel)
        edit("channels", "update", "1", body=dict(channel, name="Primary"))
        edit("channels", "test", "1")
        alert = dict(name="Errors", ruleType="new_error", channelId=1, config={})
        edit("alerts", "create", body=alert)
        edit("alerts", "update", "1", body=dict(alert, name="New errors"))
        check = dict(name="API", checkType="http", config=dict(url="http://127.0.0.1:1/"),
                     enabled=False, intervalSeconds=60, timeoutSeconds=1, failureThreshold=1)
        edit("monitors", "create", body=check)
        edit("monitors", "run", "1")
        self.login()
        self.cli("projects", "use", c.project)
        for resource, action, args in [("monitors", "show", ["1"]), ("monitors", "list", []),
                                        ("channels", "list", []), ("alerts", "list", [])]:
            view = self.cli(resource, action, *args)
            self.assertTrue(view)
            self.assertEqual(self.cli(resource, action, *args, write=True).keys(), view.keys())


def main():
    Workflows.paths = [catalog(os.environ[k]) for k in ("CLI", "WRITE_CLI")]
    Workflows.used = [set(), set()]
    loader = unittest.TestLoader()
    for edit in (False, True):
        Workflows.write_only = edit
        names = loader.getTestCaseNames(Workflows)
        if edit:
            names = ["test_" + name for name in ("account", "setup", "queries", "members", "details",
                "issues", "endpoints", "oncall", "operations", "status_pages", "documents", "extra")]
        suite = unittest.TestSuite(Workflows(name) for name in names)
        if not unittest.TextTestRunner().run(suite).wasSuccessful():
            raise SystemExit(1)
    mcp.Mcp("test_stdio").debug()
    missing = set()
    for edition, paths, used in zip(("read", "write"), Workflows.paths, Workflows.used):
        used.add("mcp")
        print(edition, len(used), "/", len(paths), "successful", sorted(paths-used))
        missing.update(paths-used)
    if missing:
        raise SystemExit(1)


if __name__ == "__main__":
    main()
