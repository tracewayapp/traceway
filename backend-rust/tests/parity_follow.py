"""SLO buckets, native span rows, empty list JSON and distribution queries, shared with the Go server."""
from contextlib import closing
from datetime import datetime, timedelta, timezone
import json
import os
from pathlib import Path
import secrets
import socket
import sqlite3
import threading
import tempfile
import time
import unittest

from ai import payload as ai_payload
from native import frame
from server import AT, PAGE, SQLITE_TELEMETRY, WINDOW, fresh, iso, serve


def parse(text):
    return datetime.fromisoformat(text.replace("Z", "+00:00")).timestamp()


def stored(t):
    return datetime.fromtimestamp(t, timezone.utc).strftime("%Y-%m-%dT%H:%M:%S.000000000Z")


def histogram(name, points):
    rows = [dict(timeUnixNano=str(t * 10**9), count="4", sum=12, min=1, max=6,
                 explicitBounds=[2, 4], bucketCounts=["1", "2", "1"]) for t in points]
    return dict(resourceMetrics=[dict(scopeMetrics=[dict(metrics=[
        dict(name=name, unit="ms", histogram=dict(aggregationTemporality=1, dataPoints=rows))])])])


class Proxy:
    """Forwards a port to a database until closed, when every connection drops and new ones are refused.
    While `hold` is cleared nothing is forwarded."""
    def __init__(self, port):
        self.upstream = int(port)
        self.port = 0
        self.hold = threading.Event()
        self.hold.set()
        self.doomed = {}
        self.open()

    def doom(self, marker=b""):
        """Every session there is now drops at the next message with `marker`, which its server never sees."""
        self.doomed = dict.fromkeys(self.sockets[::2], marker)

    def open(self):
        self.listener = socket.create_server(("127.0.0.1", self.port))
        self.port = self.listener.getsockname()[1]
        self.sockets = []
        threading.Thread(target=self.accept, args=(self.listener,), daemon=True).start()

    def accept(self, listener):
        while True:
            try:
                client, _ = listener.accept()
            except OSError:
                return
            server = socket.create_connection(("127.0.0.1", self.upstream))
            for s in (client, server):
                s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            self.sockets += [client, server]
            for a, b in ((client, server), (server, client)):
                threading.Thread(target=self.pump, args=(a, b), daemon=True).start()

    def pump(self, a, b):
        try:
            while data := a.recv(65536):
                self.hold.wait()
                if a in self.doomed and self.doomed[a] in data:
                    break
                b.sendall(data)
        except OSError:
            pass
        for s in (a, b):
            try:
                s.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass

    def close(self):
        self.listener.shutdown(socket.SHUT_RDWR)
        self.listener.close()
        for s in self.sockets:
            try:
                s.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass
            s.close()


class ParityFollow(unittest.TestCase):
    @unittest.skipUnless(json.loads(os.getenv("TEST_DATABASES", "{}")).get("DB_TYPE") == "postgres",
                         "needs ClickHouse (tests/storage.py case)")
    def test_clickhouse_outage_answers_503(self):
        settings = json.loads(os.environ["TEST_DATABASES"])
        native = Proxy(settings["CLICKHOUSE_SERVER"].rsplit(":", 1)[1])
        http = Proxy(settings["CLICKHOUSE_HTTP_URL"].rsplit(":", 1)[1])
        overrides = dict(CLICKHOUSE_SERVER=f"127.0.0.1:{native.port}", CLICKHOUSE_HTTP_URL=f"http://127.0.0.1:{http.port}")
        with tempfile.TemporaryDirectory() as d, serve(os.environ["SERVER"], Path(d), secrets.token_hex(32),
                                                       settings=overrides) as c:
            c.register()
            from server import logs
            c.call("POST", "otel/v1/logs", logs(1), token=c.ingest)
            native.close()
            http.close()
            c.call("POST", "otel/v1/logs", logs(2), token=c.ingest, status=503)
            self.assertEqual(c.last_headers["Retry-After"], "2")

    def slo_series(self, c, sli, start, end, expected):
        obj = c.call("POST", "slos", dict(name="Orders", windowDays=7, sliKind="metric", sliConfig=sli,
                                          targetPercent=95, bucketMinutes=1), scoped=True, status=201)
        body = dict(fromDate=iso(start), toDate=iso(end), intervalMinutes=1)
        for _ in range(150):
            buckets = c.call("POST", f"slos/{obj['id']}/series", body, scoped=True)["buckets"]
            if len(buckets) == expected and any(b["total"] for b in buckets):
                return buckets
            time.sleep(.2)
        self.fail(f"SLO series never filled: {buckets}")

    def test_slo_stores_empty_metric_slices(self):
        c = self.enterContext(fresh())
        c.register()
        c.call("POST", "report", frame(), token=c.ingest)
        minute = AT // 60 * 60
        buckets = self.slo_series(c, dict(metricName="orders", aggregation="avg", operator="lt", threshold=50),
                                  minute - 300, minute + 300, 10)
        self.assertEqual([parse(b["bucket"]) for b in buckets], list(range(minute - 300, minute + 300, 60)))
        self.assertEqual([(b["good"], b["total"]) for b in buckets],
                         [(1, 1) if parse(b["bucket"]) == minute else (0, 0) for b in buckets])
        # A range that starts inside a series bucket reports that bucket at the range start.
        five = minute // 300 * 300 - 300
        unaligned = c.call("POST", "slos/1/series", dict(fromDate=iso(five + 60), toDate=iso(five + 600),
                                                         intervalMinutes=5), scoped=True)["buckets"]
        self.assertEqual([parse(b["bucket"]) for b in unaligned], [five + 60, five + 300])
        queried = self.slo_series(c, dict(type="promql", query="orders", operator="lt", threshold=50),
                                  minute - 300, minute + 300, 10)
        self.assertEqual(sum(b["total"] for b in queried), sum(b["good"] for b in queried))
        self.assertGreater(sum(b["total"] for b in queried), 0)
        self.assertIn(0, [b["total"] for b in queried])

    @unittest.skipUnless(SQLITE_TELEMETRY, "reads the SQLite telemetry database")
    def test_slo_buckets_expire_after_120_days(self):
        with tempfile.TemporaryDirectory() as d:
            directory, secret = Path(d), secrets.token_hex(32)
            with serve(os.environ["SERVER"], directory, secret) as c:
                c.register()
                project = c.project
            now = int(time.time()) // 60 * 60
            rows = {now - 121 * 86400: "expired", now - 119 * 86400: "kept", now - 3600: "recent"}
            with closing(sqlite3.connect(directory / "traceway_telemetry.db")) as db:
                db.executemany("INSERT INTO slo_buckets(project_id,slo_id,bucket_start,good,total,computed_at) VALUES(?,?,?,?,?,?)",
                               [(project, 7, stored(t), 1, 1, stored(now)) for t in rows])
                db.commit()
            with serve(os.environ["SERVER"], directory, secret):
                for _ in range(100):
                    with closing(sqlite3.connect(directory / "traceway_telemetry.db")) as db:
                        left = {r[0] for r in db.execute("SELECT bucket_start FROM slo_buckets WHERE slo_id=7")}
                    if len(left) < 3:
                        break
                    time.sleep(.1)
            self.assertEqual(left, {stored(t) for t, name in rows.items() if name != "expired"})

    @unittest.skipUnless(SQLITE_TELEMETRY, "reads the SQLite telemetry database")
    def test_native_span_metadata_columns(self):
        c = self.enterContext(fresh())
        c.register()
        unnamed = frame()
        del unnamed["serverName"]
        unnamed["collectionFrames"][0]["traces"] = [dict(endpoint="GET /bare", recordedAt=iso(AT), duration=1000)]
        for data in (frame(), unnamed):
            c.call("POST", "report", data, token=c.ingest)
        with closing(sqlite3.connect(c.directory / "traceway_telemetry.db")) as db:
            rows = dict(((name, (resource, scope, events, links, attributes)) for name, resource, scope, events, links, attributes in
                         db.execute("SELECT name,resource,scope,events,links,span_attributes FROM spans_v2")))
        self.assertEqual(set(rows), {"GET /orders", "db", "find", "cleanup", "GET /missing", "GET /bare"})
        for name, (resource, scope, events, links, attributes) in rows.items():
            with self.subTest(span=name):
                self.assertEqual(scope, '{"attributes":{}}')
                self.assertEqual(resource, '{"attributes":{}}' if name == "GET /bare" else '{"attributes":{"service.name":"api"}}')
                self.assertEqual((events, links), ("[]", "[]"))
        self.assertEqual(rows["GET /orders"][4], '{"customer":"north"}')

    @unittest.skipIf(json.loads(os.getenv("TEST_DATABASES", "{}")).get("DB_TYPE") == "postgres",
                     "Go's ClickHouse repositories return other lists as null")
    def test_empty_lists_are_null_like_go(self):
        c = self.enterContext(fresh())
        c.register()

        def post(path, page=1, size=50, **extra):
            return c.call("POST", path, dict(WINDOW, pagination=dict(page=page, pageSize=size), **extra), scoped=True)
        for path in ("endpoints/grouped", "tasks/grouped"):
            self.assertEqual(post(path)["data"], [], path)
        self.assertIsNone(post("ai-traces/grouped")["data"])
        overview = c.call("GET", "dashboard/overview", scoped=True)
        self.assertEqual((overview["worstEndpoints"], overview["recentIssues"]), ([], []))
        self.assertEqual(post("ai-conversations/grouped")["facets"], dict(models=[], tools=None))
        self.assertEqual(post("ai-users/grouped")["data"], [])
        self.assertEqual(post("endpoints")["data"], [])

        c.call("POST", "report", frame(), token=c.ingest)
        c.call("POST", "otel/v1/traces", ai_payload(), token=c.ingest)
        self.assertEqual(len(post("endpoints/grouped")["data"]), 2)
        self.assertEqual(post("endpoints/grouped", search="nothing")["data"], [])
        self.assertEqual(post("endpoints/grouped", page=9)["data"], [])
        self.assertEqual(len(post("tasks/grouped")["data"]), 1)
        self.assertEqual(post("tasks/grouped", page=2, size=1)["data"], [])
        self.assertEqual(post("tasks/grouped", page=2, size=1, orderBy="p50_duration")["data"], [])
        self.assertEqual(post("tasks/grouped", page=3, size=1, orderBy="p95_duration")["data"], [])
        self.assertEqual(len(post("ai-traces/grouped")["data"]), 1)
        self.assertEqual(post("ai-traces/grouped", page=2, size=1)["data"], [])
        self.assertIsNone(post("ai-traces/grouped", page=3, size=1)["data"])
        self.assertEqual(post("ai-conversations/grouped")["facets"]["models"], ["m0", "m1"])

    def test_whole_range_distribution_keeps_a_single_bucket_time(self):
        c = self.enterContext(fresh())
        c.register()
        boundary = (int(time.time()) - 1800) // 600 * 600 + 600
        c.call("POST", "otel/v1/metrics", histogram("single", [boundary - 30]), token=c.ingest)
        c.call("POST", "otel/v1/metrics", histogram("split", [boundary - 30, boundary + 30]), token=c.ingest)

        def query(name, aggregation="count"):
            body = {"from": iso(boundary - 300), "to": iso(boundary + 240), "wholeRange": True,
                    "queries": [dict(name=name, aggregation=aggregation)]}
            return c.call("POST", "metrics/query", body, scoped=True)["results"][0]["series"].get("__all__")
        for name, count in (("single", 4), ("split", 8)):
            for _ in range(150):
                if (query(name) or [{}])[0].get("value") == count:
                    break
                time.sleep(.2)
        # 540 seconds ask for 10 minute buckets: boundary - 600 holds the one point.
        self.assertEqual(query("single"), [dict(timestamp=iso(boundary - 600), value=4)])
        self.assertEqual(query("split"), [dict(timestamp=iso(boundary - 300), value=8)])
        self.assertEqual(query("single", "max"), [dict(timestamp=iso(boundary - 600), value=6)])
        self.assertEqual(query("split", "p50")[0]["timestamp"], iso(boundary - 300))

if __name__ == "__main__":
    unittest.main()
