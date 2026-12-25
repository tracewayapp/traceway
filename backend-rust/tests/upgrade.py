"""Exercise Go -> Rust -> Rust -> Go -> Rust on one set of persistent stores."""

import gzip
import json
import os
import re
import secrets
import sqlite3
import subprocess
import tempfile
import time
import unittest
from zoneinfo import ZoneInfo
from contextlib import closing, contextmanager
from datetime import datetime, timedelta, timezone
from http.client import HTTPConnection
from pathlib import Path
from urllib.parse import urlparse

from cancellation import DatabaseCase
from native import HEX, SESSION, frame
from server import AT, CLICKHOUSE, PAGE, REGISTRATION, TRACE, WINDOW, iso, logs, metrics, serve
from traces import batch as spans

import symbols
from sdk import rule


class Upgrade(DatabaseCase):
    def setUp(self):
        self.directory = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.key = secrets.token_hex(32)
        self.settings = json.loads(os.getenv("TEST_DATABASES", "{}"))
        self.postgres = self.settings.get("DB_TYPE") == "postgres"
        self.rust = Path(os.environ["SERVER"]).resolve()
        self.go = Path(os.environ["GO_SERVER"]).resolve()
        self.assertFalse(self.rust.samefile(self.go))

    @contextmanager
    def reopen(self, binary, **settings):
        with serve(binary, self.directory, self.key, settings=settings) as self.c:
            self.c.token, self.c.project, self.c.ingest = self.token, self.project, self.ingest
            yield

    def call(self, method, path, body=None, status=200, **opts):
        return self.c.call(method, path, body, scoped=True, status=status, **opts)

    def seed(self):
        c = self.c
        c.register()
        self.token, self.project, self.ingest = c.token, c.project, c.ingest
        self.url = "http://127.0.0.1:8000/health"
        check = self.call(
            "POST",
            "synthetics/checks",
            {
                "name": "Shop",
                "checkType": "http",
                "intervalSeconds": 3600,
                "timeoutSeconds": 3,
                "failureThreshold": 2,
                "enabled": False,
                "config": {"url": self.url},
            },
            201,
        )
        self.monitor = "synthetics/checks/" + str(check["id"])
        channel = self.call(
            "POST",
            "notification-channels",
            {"name": "Sink", "channelType": "webhook", "config": {"url": self.url}, "enabled": False},
            201,
        )
        self.channel = channel["id"]
        self.call(
            "POST",
            "notification-rules",
            {
                "name": "Crash",
                "ruleType": "new_error",
                "config": {"ignorePatterns": ["*skip*"]},
                "channelId": self.channel,
                "enabled": False,
            },
            201,
        )
        self.pat = c.call("POST", "personal-access-tokens", {"name": "upgrade"}, status=201)["token"]
        self.refresh = c.call("POST", "login", dict(REGISTRATION, scope="traceway:read"))["refreshToken"]
        self.filter = self.call(
            "POST", "saved-filters", {"page": "logs", "name": "Orders", "query": "search=Order"}, 201
        )
        self.doc = self.call(
            "POST", "post-mortems", {"title": "Outage", "contentMd": "Go history", "tags": ["api"]}, 201
        )
        # PostgreSQL keeps microseconds. Use the persisted revision returned by a Go read.
        self.doc = self.call("GET", "post-mortems/" + str(self.doc["id"]))
        dashboard = self.call("POST", "dashboards", {"name": "Upgrade"}, 201)
        self.dashboard = "dashboards/" + str(dashboard["id"])
        widget = self.call(
            "POST",
            self.dashboard + "/widgets",
            {"title": "Orders", "widgetType": "line_chart", "config": {"sources": [{"name": "orders"}]}},
            201,
        )
        self.widget = widget["id"]
        self.call("PUT", self.dashboard + "/widgets/" + self.widget + "/star", {})
        c.call(
            "POST",
            "report",
            gzip.compress(json.dumps(frame()).encode()),
            headers={"Content-Encoding": "gzip"},
            token=c.ingest,
        )
        for signal, payload in [("traces", spans()), ("metrics", metrics()), ("logs", logs(256))]:
            c.call("POST", "otel/v1/" + signal, payload, token=c.ingest)
        web = self.call("POST", "projects", {"name": "Browser", "framework": "react"}, 201)
        self.web, self.web_ingest = web["id"], web["token"]
        c.project, c.ingest = self.web, self.web_ingest
        self.call("POST", "sdk-config/rules", rule("stream"), 201)
        self.symbols = symbols.Symbols()
        self.symbols.c = c
        self.symbols.token = self.symbols.rotate()
        self.symbols.upload("bundle.js")
        self.symbols.send()
        self.symbols.verify(1)
        c.project, c.ingest = self.project, self.ingest
        self.original_span = self.raw()
        self.assertTrue(self.original_span)
        self.check_data(False)

    def raw(self):
        return self.call("GET", f"otel/spans/{TRACE}/{1:016x}?at={iso(AT)}")

    def check_data(self, updated, *, preferences=True):
        c = self.c
        projects = c.call("GET", "projects", token=self.pat)
        self.assertEqual({row["id"] for row in projects}, {self.project, self.web})
        self.assertEqual(c.query(toDate=iso(AT + 300))["pagination"]["total"], 256 + int(updated))
        self.assertEqual(c.query(search="Order 255", toDate=iso(AT + 300))["pagination"]["total"], 1)
        self.assertEqual(self.raw(), self.original_span)
        span_rows = self.call("POST", "spans/search", dict(WINDOW, **PAGE, traceId=HEX))["data"]
        self.assertEqual({row["name"] for row in span_rows}, {"GET /orders", "db", "find"})
        (issue,) = self.call("POST", "exception-stack-traces", dict(WINDOW, **PAGE))["data"]
        detail = self.call(
            "POST", "exception-stack-traces/" + issue["exceptionHash"], dict(WINDOW, **PAGE)
        )
        self.assertEqual(detail["sessionId"], SESSION)
        self.assertEqual(detail["relatedEntity"]["traceId"], HEX)
        query = {
            "from": WINDOW["fromDate"],
            "to": WINDOW["toDate"],
            "wholeRange": True,
            "queries": [{"name": name, "aggregation": "sum"} for name in ("orders", "temp")],
        }
        results = self.call("POST", "metrics/query", query)["results"]
        self.assertEqual([row["series"]["__all__"][0]["value"] for row in results], [42, 3])
        (channel,) = self.call("GET", "notification-channels")["channels"]
        self.assertEqual((channel["id"], channel["enabled"]), (self.channel, False))
        (alert,) = self.call("GET", "notification-rules")["rules"]
        self.assertEqual(
            (alert["channelId"], alert["config"]["ignorePatterns"]), (self.channel, ["*skip*"])
        )
        check = self.call("GET", self.monitor)["check"]
        self.assertEqual((check["enabled"], check["config"]["url"]), (False, self.url))
        preview = c.call("POST", "sdk-config/preview?projectId=" + self.web, {"attributes": {}})
        self.assertEqual(preview["settings"]["signals"]["console"]["mode"], "stream")
        (widget,) = self.call("GET", self.dashboard)["widgets"]
        self.assertEqual(widget["title"], "Orders updated" if updated else "Orders")
        self.assertEqual(widget["config"]["sources"][0]["name"], "orders")
        self.assertEqual((widget["id"], widget["isStarred"]), (self.widget, True))
        self.assertEqual(self.call("GET", "saved-filters?page=logs")["data"][0]["id"], self.filter["id"])
        doc = self.call("GET", "post-mortems/" + str(self.doc["id"]))
        self.assertEqual(
            (doc["contentMd"], doc["tags"]), ("Rust edit" if updated else "Go history", ["api"])
        )
        self.assertEqual(
            c.call("POST", "logs?projectId=" + self.web, dict(WINDOW, **PAGE))["pagination"]["total"], 0
        )
        if updated:
            (row,) = c.query(search="Rust after upgrade")["data"]
            self.assertEqual(row["body"], "Rust after upgrade")
            if preferences:
                self.assertEqual(c.call("GET", "me/preferences")["language"]["locale"], "zh-CN")
            self.assertGreater(
                self.call("GET", "saved-filters?page=spans")["data"][0]["id"], self.filter["id"]
            )

    def update(self):
        c = self.c
        c.call("POST", "login", REGISTRATION)
        rotated = c.call(
            "POST", "auth/token", {"grant_type": "refresh_token", "refresh_token": self.refresh}
        )
        self.assertEqual(rotated["scope"], "traceway:read")
        self.refresh = rotated["refresh_token"]
        c.call("PUT", "me/preferences/language", {"locale": "zh-CN"})
        self.call(
            "PUT",
            self.dashboard + "/widgets/" + self.widget,
            {
                "title": "Orders updated",
                "widgetType": "line_chart",
                "config": {"sources": [{"name": "orders"}]},
            },
        )
        self.call(
            "PUT",
            "post-mortems/" + str(self.doc["id"]),
            {
                "title": "Outage",
                "tags": ["api"],
                "contentMd": "Rust edit",
                "expectedUpdatedAt": self.doc["updatedAt"],
            },
        )
        self.call(
            "POST", "saved-filters", {"page": "spans", "name": "After upgrade", "query": "name=db"}, 201
        )
        batch = logs(1)
        record = batch["resourceLogs"][0]["scopeLogs"][0]["logRecords"][0]
        record["body"]["stringValue"] = "Rust after upgrade"
        record["timeUnixNano"] = str((AT + 157) * 10**9)
        c.call("POST", "otel/v1/logs", batch, token=self.ingest)
        c.project, c.ingest = self.web, self.web_ingest
        self.symbols.c = c
        self.symbols.send()
        self.symbols.verify(2)
        c.project, c.ingest = self.project, self.ingest

    def ledger(self):
        if self.postgres:
            main = self.sql("SELECT version FROM schema_migrations WHERE NOT dirty")
            self.assertEqual(len(main), 1)
            url = urlparse(self.settings["CLICKHOUSE_HTTP_URL"])
            with closing(HTTPConnection(url.hostname, url.port, timeout=10)) as conn:
                conn.request(
                    "POST",
                    "/",
                    "SELECT version,dirty FROM schema_migrations ORDER BY sequence DESC LIMIT 1",
                    headers={
                        "X-ClickHouse-User": self.settings["CLICKHOUSE_USERNAME"],
                        "X-ClickHouse-Key": self.settings["CLICKHOUSE_PASSWORD"],
                        "X-ClickHouse-Database": self.settings["CLICKHOUSE_DATABASE"],
                    },
                )
                res = conn.getresponse()
                self.assertEqual(res.status, 200)
                version, dirty = res.read().split()
                self.assertEqual(dirty, b"0")
            return int(main[0]), int(version)
        main = self.directory / "traceway.db"
        telemetry = self.directory / "traceway_telemetry.duckdb"
        if not telemetry.exists():
            telemetry = self.directory / "traceway_telemetry.db"
        files = (main, telemetry)
        identities = [(p.stat().st_dev, p.stat().st_ino) for p in files]
        if hasattr(self, "identities"):
            self.assertEqual(identities, self.identities)
        self.identities = identities

        def versions(file):
            query = "SELECT version FROM schema_migrations ORDER BY version"
            if file.suffix == ".duckdb":
                return subprocess.check_output(
                    ["duckdb", "-readonly", "-csv", "-noheader", file, "-c", query], text=True
                ).splitlines()
            with closing(sqlite3.connect(file.as_uri() + "?mode=ro", uri=True)) as db:
                self.assertEqual(db.execute("PRAGMA quick_check").fetchall(), [("ok",)])
                self.assertEqual(db.execute("PRAGMA foreign_key_check").fetchall(), [])
                return [row[0] for row in db.execute(query)]

        return tuple(versions(file) for file in files)

    def check_times(self):
        """SQLite compares times as text, so what both servers wrote has to look the same."""
        with closing(sqlite3.connect((self.directory / "traceway.db").as_uri() + "?mode=ro", uri=True)) as db:
            for table, column, layouts in stored_times(db):
                self.assertEqual(len(layouts), 1, f"{table}.{column}: {layouts}")

    def check_schema(self, before, after):
        root = Path(__file__).resolve().parents[2] / "backend/app/migrations"

        def migrations(kind):
            return sorted(p.name.removesuffix(".up.sql") for p in (root / kind).glob("*.up.sql"))

        if self.postgres:
            expected = tuple(int(migrations(kind)[-1][:4]) for kind in ("pg", "ch"))
            self.assertEqual(after, expected)
            for old, new in zip(before, after):
                self.assertLessEqual(old, new)
        else:
            telemetry = (
                "duckdb_telemetry"
                if (self.directory / "traceway_telemetry.duckdb").exists()
                else "sqlite_telemetry"
            )
            for kind, old, new in zip(("sqlite", telemetry), before, after):
                self.assertEqual(new, migrations(kind))
                self.assertEqual(old, new[: len(old)])
        if os.getenv("TEST_OLD_SCHEMA") == "1":
            if self.postgres:
                self.assertEqual(before, (177, 122))
            else:
                self.assertTrue(before[0][-1].startswith("0097_"))
            self.assertNotEqual(before[0], after[0])

    def test_in_place(self):
        with serve(self.go, self.directory, self.key) as self.c:
            self.seed()
        before = self.ledger()

        old = os.getenv("TEST_OLD_SCHEMA") == "1"
        fallback = self.go
        migration = {}
        if self.postgres:
            with self.assertRaises(RuntimeError):
                with self.reopen(self.rust, CLICKHOUSE_HTTP_URL="http://127.0.0.1:0"):
                    self.fail("Rust started without a usable ClickHouse HTTP listener")
            self.assertEqual(self.ledger(), before)
            # Set for a release whose migrations end before this checkout's.
            if os.getenv("GO_FALLBACK"):
                with self.assertRaisesRegex(RuntimeError, "RUST_ALLOW_SCHEMA_UPGRADE"):
                    with self.reopen(self.rust):
                        self.fail("Rust silently made the previous Go release unusable")
                self.assertEqual(self.ledger(), before)
                with self.reopen(self.go):
                    self.check_data(False)
                fallback = Path(os.environ["GO_FALLBACK"]).resolve()
                migration["RUST_ALLOW_SCHEMA_UPGRADE"] = "true"

        with self.reopen(self.rust, **migration):
            self.check_data(False)
            self.update()
            self.check_data(True)
        upgraded = self.ledger()
        self.check_schema(before, upgraded)

        with self.reopen(self.rust):
            self.check_data(True)
            self.c.call(
                "POST", "auth/token", {"grant_type": "refresh_token", "refresh_token": self.refresh}
            )
            self.c.project = self.web
            self.symbols.c = self.c
            self.symbols.verify(2)
        self.assertEqual(self.ledger(), upgraded)

        with self.reopen(fallback):
            self.check_data(True, preferences=not old or self.postgres)
            batch = logs(1)
            record = batch["resourceLogs"][0]["scopeLogs"][0]["logRecords"][0]
            record["body"]["stringValue"] = "Go after rollback"
            record["timeUnixNano"] = str((AT + 159) * 10**9)
            self.c.call("POST", "otel/v1/logs", batch, token=self.ingest)
            pat = self.c.call("POST", "personal-access-tokens", {"name": "rollback"}, status=201)

        with self.reopen(self.rust):
            c = self.c
            self.assertEqual(len(c.call("GET", "projects", token=pat["token"])), 2)
            self.assertEqual(c.query(toDate=iso(AT + 300))["pagination"]["total"], 258)
            for body in ("Go after rollback", "Rust after upgrade", "Order 255"):
                self.assertEqual(c.query(search=body, toDate=iso(AT + 300))["pagination"]["total"], 1)
            self.assertEqual(c.call("GET", "me/preferences")["language"]["locale"], "zh-CN")
            self.assertEqual(self.raw(), self.original_span)
        self.assertEqual(self.ledger(), upgraded)
        if not self.postgres:
            self.check_times()


@unittest.skipIf(CLICKHOUSE, "PostgreSQL compares times as times")
class Times(unittest.TestCase):
    """What one server says is due or over, the other one says too, on the day of the switch."""

    def test_from_go(self):
        self.switch(os.environ["GO_SERVER"], os.environ["SERVER"])

    def test_to_go(self):
        self.switch(os.environ["SERVER"], os.environ["GO_SERVER"])

    def switch(self, first, second):
        directory = Path(self.enterContext(tempfile.TemporaryDirectory()))
        key = secrets.token_hex(32)
        polls = {"ONCALL_POLL_SECONDS": "5"}
        with serve(first, directory, key, settings=polls) as c:
            c.register()
            token = c.token
            c.call("POST", "forgot-password", {"email": REGISTRATION["email"]}, token="")
            reset = re.findall(rb"reset-password\?token=([0-9a-f-]{36})", self.printed(c, b"reset-password"))[-1].decode()
            org = 1
            step = {"targets": [{"type": "user", "id": c.call("GET", f"organizations/{org}/members")[0]["id"]}],
                    "delayMinutes": 30}
            policy = c.call("POST", f"organizations/{org}/escalation-policies",
                            {"name": "Orders", "definition": {"steps": [step, step], "repeatCount": 3}}, status=201)
            channel = c.call("POST", "notification-channels", {"name": "On call", "channelType": "escalation",
                             "config": {"policyId": policy["id"]}, "enabled": True}, scoped=True, status=201)
            rule = c.call("POST", "notification-rules", {"name": "Crash", "ruleType": "new_error", "config": {},
                          "channelId": channel["id"], "enabled": True}, scoped=True, status=201)["id"]
            c.call("POST", f"notification-channels/{channel['id']}/test", {}, scoped=True)
            for _ in range(100):
                (page,) = c.call("POST", "pages", PAGE, scoped=True)["data"]
                if page["escalationLevel"] == 0:
                    break
                time.sleep(0.1)
            else:
                self.fail("the first step did not happen")
            c.call("POST", f"notification-rules/{rule}/snooze", {"minutes": 120}, scoped=True)
        with serve(second, directory, key, settings=polls) as c:
            c.token, c.project = token, page["projectId"]
            self.assertTrue(c.call("GET", "password-reset/" + reset, token="")["valid"])
            time.sleep(6)
            (after,) = c.call("POST", "pages", PAGE, scoped=True)["data"]
            self.assertEqual(after["lastEscalatedAt"], page["lastEscalatedAt"], "the next step is due in half an hour")
        with closing(sqlite3.connect(directory / "traceway.db")) as db:
            # Moves everything half an hour and a bit into the past, in the layout it was written in.
            (due,) = db.execute("SELECT next_escalation_at FROM pages").fetchone()
            earlier = datetime.fromisoformat(due[:19]) - timedelta(minutes=31)
            separator = due[10]
            db.execute("UPDATE pages SET next_escalation_at=?", (earlier.isoformat(separator) + due[19:],))
            db.commit()
        with serve(second, directory, key, settings=polls) as c:
            c.token, c.project = token, page["projectId"]
            for _ in range(100):
                (after,) = c.call("POST", "pages", PAGE, scoped=True)["data"]
                if after["lastEscalatedAt"] > page["lastEscalatedAt"]:
                    return
                time.sleep(0.1)
            self.fail("the next step was due and did not happen")

    def test_a_local_time_zone(self):
        key = secrets.token_hex(32)
        for zone in ["Europe/Berlin", "America/Los_Angeles"]:
            with self.subTest(zone):
                directory = Path(self.enterContext(tempfile.TemporaryDirectory()))
                with serve(os.environ["GO_SERVER"], directory, key, settings={"TZ": zone}) as c:
                    c.register()
                    token = c.token
                    c.call("POST", "organizations/1/invitations", {"email": "new@example.com", "role": "user"}, status=201)
                    c.call("POST", "forgot-password", {"email": REGISTRATION["email"]}, token="")
                    self.printed(c, b"reset-password")
                    invitation, reset = (re.findall(path + rb"([0-9a-f-]{36})", self.printed(c, b"reset-password"))[-1].decode()
                                         for path in [rb"invitation\S*?[/=]", rb"reset-password\?token="])
                with closing(sqlite3.connect(directory / "traceway.db")) as db:
                    if db.execute("SELECT 1 FROM invitations WHERE expires_at LIKE '%+0000 UTC%'").fetchone():
                        # This server writes UTC, and releases up to 2.1.21 wrote the zone of their host.
                        local = datetime.now().astimezone(ZoneInfo(zone)) + timedelta(minutes=30)
                        text = local.strftime("%Y-%m-%d %H:%M:%S.%f %z %Z")
                        db.execute("UPDATE invitations SET expires_at=?", (text,))
                        db.execute("UPDATE users SET password_reset_expires_at=?", (text,))
                        db.commit()
                with serve(os.environ["SERVER"], directory, key) as c:
                    c.token = token
                    (listed,) = c.call("GET", "organizations/1/invitations")
                    self.assertGreater(datetime.fromisoformat(listed["expiresAt"]), datetime.now(timezone.utc))
                    c.call("GET", "invitations/" + invitation, token="")
                    c.call("POST", f"invitations/{invitation}/accept", {"name": "New", "password": "testing-123"},
                           token="", status=201)
                    self.assertTrue(c.call("GET", "password-reset/" + reset, token="")["valid"])
                    c.call("POST", "password-reset/" + reset, {"password": "testing-456"}, token="")
                    self.assertFalse(c.call("GET", "password-reset/" + reset, token="")["valid"])

    def printed(self, c, text):
        for _ in range(100):
            c.output.seek(0)
            output = c.output.read()
            if text in output:
                return output
            time.sleep(0.05)
        self.fail(f"the server printed no {text}")


LAYOUTS = {
    "RFC 3339": re.compile(r"\d{4}-\d\d-\d\dT[\d:.]+Z"),
    "Go": re.compile(r"\d{4}-\d\d-\d\d [\d:.]+ \+0000 UTC( m=.*)?"),
}


def stored_times(db):
    """Each column that holds times, with the layouts it holds. Defaults of the schema leave out the zone."""
    tables = db.execute("SELECT name FROM sqlite_master WHERE type='table'").fetchall()
    for (table,) in tables:
        for _, column, *_ in db.execute(f'PRAGMA table_info("{table}")').fetchall():
            values = [value for (value,) in db.execute(f'SELECT DISTINCT "{column}" FROM "{table}"')
                      if isinstance(value, str)]
            layouts = {name for name, layout in LAYOUTS.items() for value in values if layout.fullmatch(value)}
            if layouts:
                yield table, column, layouts


if __name__ == "__main__":
    unittest.main()
