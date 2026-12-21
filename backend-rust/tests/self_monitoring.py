"""Self-monitoring (MONITORING_TRACEWAY_URL) sends what Go's traceway package sends.

A local OTLP/HTTP receiver records every export of one server run: the transport, the resource,
request spans with otelgin's attributes and their error events, statement and task spans, log
records and metric shapes. The same assertions hold for the Go and the Rust server.
"""
import json
import os
from pathlib import Path
import re
import secrets
import sqlite3
import tempfile
import time
import unittest
from contextlib import closing

from otlp_sink import Sink, attrs
from server import SQLITE_TELEMETRY, TRACE, fresh, logs, serve

FRAMES = re.compile(r"(?:\S+\(\)\n    \S+:\d+\n)+")
REQUEST_KEYS = {"server.address", "http.request.method", "url.scheme", "server.port", "network.peer.address",
                "network.peer.port", "client.address", "url.path", "network.protocol.version", "http.route",
                "http.response.status_code"}
STATEMENT_KEYS = {"db.system.name", "db.namespace", "db.operation.name", "db.query.text"}


@unittest.skipUnless(SQLITE_TELEMETRY, "reads the SQLite main database")
class SelfMonitoring(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.sink = sink = Sink()
        path = Path(tempfile.mkdtemp())
        cfg = path / "bootstrap.yml"
        cfg.write_text("""organization: {name: Shop}
users: [{email: test@example.com, role: owner, password: test-1234}]
projects: [{name: Store, token: checkout-1234567}, {name: Hidden}]
""")
        settings = {"BOOTSTRAP_FILE": str(cfg), "OTEL_SERVICE_NAME": "observed",
                    "OTEL_RESOURCE_ATTRIBUTES": "deployment.environment=test,broken,team=core%20a",
                    "PORTS": "{port},notaport",
                    "MONITORING_TRACEWAY_URL": f"tok-123@http://127.0.0.1:{sink.port}/api/report"}
        with serve(os.environ["SERVER"], path, secrets.token_hex(32), settings=settings) as c:
            c.token = c.call("POST", "login", {"email": "test@example.com", "password": "test-1234"})["token"]
            c.project = next(p["id"] for p in c.call("GET", "projects") if p["name"] == "Store")
            c.call("GET", "projects", headers={"traceparent": f"00-{TRACE}-eeeeeeeeeeeeeeee-00",
                                               "User-Agent": "probe/1"})
            c.call("GET", "password-reset/single-use-secret")
            c.call("POST", "otel/v1/logs", logs(3), token="checkout-1234567")
            c.call("GET", "projects", token="tok-123", status=401)
            c.call("PUT", "dashboards/reorder", {"ids": "x"}, scoped=True, status=400)
            with closing(sqlite3.connect(path / "traceway.db")) as db:
                db.execute("DROP TABLE saved_filters")
                db.commit()
            c.call("GET", "saved-filters?page=logs", scoped=True, status=500)
            c.conn.request("POST", "/mcp", json.dumps({"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {
                "protocolVersion": "2025-03-26", "capabilities": {}, "clientInfo": {"name": "t", "version": "1"}}}),
                {"Authorization": "Bearer " + c.token, "Content-Type": "application/json",
                 "Accept": "application/json, text/event-stream"})
            r = c.conn.getresponse()
            cls.mcp_bytes = len(r.read())
            assert r.status == 200, r.status
            time.sleep(1)
        sink.close()
        spans = [(r, s, sp) for r, s, sp in sink.spans]
        cls.resources = [r for r, _, _ in spans + sink.logs + sink.metrics]
        cls.spans = [dict(sp, scope=s.get("name"), scope_version=s.get("version", ""), attrs=attrs(sp.get("attributes")))
                     for _, s, sp in spans]
        cls.logs = [dict(l, scope=s.get("name"), attrs=attrs(l.get("attributes"))) for _, s, l in sink.logs]
        cls.metrics = sink.metrics

    def named(self, name):
        return [s for s in self.spans if s["name"] == name]

    def request(self, name):
        found = [s for s in self.named(name) if s.get("kind") == 2]
        self.assertTrue(found, f"no request span {name}: {sorted({s['name'] for s in self.spans})}")
        return found[0]

    def under(self, root):
        return [s for s in self.spans if s["traceId"] == root["traceId"] and s is not root]

    def test_transport_and_resource(self):
        paths = {p for p, _, _ in self.sink.requests}
        self.assertEqual(paths, {"/api/otel/v1/traces", "/api/otel/v1/logs", "/api/otel/v1/metrics"})
        for _, _, headers in self.sink.requests:
            self.assertEqual(headers.get("content-type"), "application/x-protobuf")
            self.assertEqual(headers.get("content-encoding"), "gzip")
            self.assertEqual(headers.get("authorization"), "Bearer tok-123")
        for r in self.resources:
            self.assertEqual(r["service.name"], "observed")
            self.assertEqual((r["deployment.environment"], r["team"]), ("test", "core a"))
            self.assertNotIn("broken", r)
            self.assertEqual(r["telemetry.sdk.name"], "opentelemetry")
            self.assertIn("telemetry.sdk.language", r)

    def test_request_spans(self):
        for name in ["POST /api/login", "GET /api/projects", "GET /api/password-reset/:token",
                     "POST /api/otel/v1/logs", "PUT /api/dashboards/reorder", "GET /api/saved-filters", "POST /mcp"]:
            span = self.request(name)
            self.assertEqual(span["scope"], "go.opentelemetry.io/contrib/instrumentation/github.com/gin-gonic/gin/otelgin")
            self.assertEqual(REQUEST_KEYS - set(span["attrs"]), set(), name)
            self.assertEqual(span["attrs"]["http.route"], name.split(" ", 1)[1])
            self.assertEqual(span["attrs"]["server.address"], "observed")
        traced = next(s for s in self.named("GET /api/projects") if s["attrs"].get("user_agent.original") == "probe/1")
        self.assertEqual((traced["traceId"], traced["parentSpanId"], traced["flags"]), (TRACE, "e" * 16, 0x301))
        reset = self.request("GET /api/password-reset/:token")
        self.assertEqual(reset["attrs"]["url.path"], "/api/password-reset/:token")
        self.assertNotIn("single-use-secret", json.dumps(self.spans))
        self.assertNotIn("user_agent.original", reset["attrs"])
        stream = self.request("POST /mcp")["attrs"]
        self.assertTrue(stream.get("traceway.is_stream"))
        self.assertEqual(stream.get("http.response.body.size"), self.mcp_bytes)
        self.assertNotIn("http.response.body.size", self.request("GET /api/saved-filters")["attrs"])
        rejected = self.request("PUT /api/dashboards/reorder")
        self.assertEqual((rejected["attrs"]["http.response.status_code"], rejected.get("status", {}).get("code", 0)), (400, 0))
        ingest = self.request("POST /api/otel/v1/logs")
        self.assertEqual(ingest["attrs"]["ingest.log_records.rows"], "3")
        self.assertIn("project_id", ingest["attrs"])
        self.assertEqual([s for s in self.under(ingest) if s.get("kind") == 3], [], "ingest statements are not traced")
        # The monitoring token's own requests and the opamp poll are never traced.
        self.assertEqual(len([s for s in self.spans if s["name"] == "GET /api/projects" and
                              s["attrs"].get("http.response.status_code") == 401]), 0)

    def test_errors_carry_frames(self):
        failed = self.request("GET /api/saved-filters")
        status = failed.get("status", {})
        self.assertEqual(status.get("code"), 2)
        self.assertTrue(status["message"].startswith("Error #01: ") and status["message"].endswith("\n"), status)
        self.assertEqual(failed["attrs"]["error.type"], "*traceway.StackTraceError")
        events = [attrs(e["attributes"]) for e in failed.get("events", []) if e["name"] == "exception"]
        self.assertEqual(len(events), 1)
        event = events[0]
        self.assertEqual(event["exception.type"], "*traceway.StackTraceError")
        self.assertIn("saved_filters", event["exception.message"])
        self.assertTrue(FRAMES.fullmatch(event["exception.stacktrace"]), event["exception.stacktrace"])

    def test_statement_spans(self):
        statements = [s for s in self.spans if s.get("kind") == 3]
        self.assertTrue(statements)
        ids = {s["spanId"] for s in self.spans}
        for s in statements:
            self.assertEqual(STATEMENT_KEYS - set(s["attrs"]), set(), s["name"])
            self.assertEqual(s["attrs"]["db.system.name"], "sqlite")
            self.assertIn(s["attrs"]["db.namespace"], {"main", "telemetry"})
            self.assertIn(s["parentSpanId"], ids)
            op, table = s["attrs"]["db.operation.name"], s["attrs"].get("db.collection.name")
            self.assertEqual(s["name"], f"{op} {table}" if table else op)
            self.assertNotIn(op, {"BEGIN", "COMMIT", "ROLLBACK"})
        broken = [s for s in statements if s["name"] == "SELECT saved_filters"]
        self.assertEqual(len(broken), 1)
        self.assertEqual(broken[0]["status"]["code"], 2)
        self.assertIn("no such table: saved_filters", broken[0]["status"]["message"])
        self.assertEqual(broken[0].get("events", []), [])
        self.assertTrue([s for s in self.under(self.request("POST /api/login")) if s["name"] == "SELECT users"])

    def test_task_spans(self):
        task = [s for s in self.named("retention.telemetry") if s.get("kind") == 5]
        self.assertEqual(len(task), 1)
        self.assertEqual(task[0].get("parentSpanId", ""), "")
        children = {s["name"] for s in self.under(task[0])}
        self.assertIn("DELETE log_records", children)
        for idle in ["retention.auth_tokens", "retention.oauth_sessions", "outbox.drain", "notifications.evaluate"]:
            self.assertEqual(self.named(idle), [], idle)

    def test_logs(self):
        bodies = {l.get("body", {}).get("stringValue"): l for l in self.logs}
        self.assertEqual(bodies["Self-monitoring enabled (service name: observed)"]["severityNumber"], 9)
        for prefix in ["SQLite database opened at ", "migrations: applying sqlite/0001_schema",
                       "Starting server on ", "Bootstrap: created organization \"Shop\" with 1 users and 2 projects",
                       "Starting notification evaluator", "Starting auth_tokens prune worker (interval: 24h0m0s)"]:
            self.assertTrue([b for b in bodies if b and b.startswith(prefix)], prefix)
        warning = [l for b, l in bodies.items() if b and b.startswith("WARNING: not listening on :notaport")]
        self.assertEqual([(w["severityNumber"], w["severityText"]) for w in warning], [(13, "WARN")])
        self.assertFalse([b for b in bodies if b and "was given the token" in b], "LogfLocal lines are not exported")
        for l in self.logs:
            self.assertEqual(l["scope"], "github.com/tracewayapp/traceway/backend/v2")
            self.assertEqual(l["severityText"], {9: "INFO", 13: "WARN", 17: "ERROR", 21: "FATAL"}[l["severityNumber"]])

    def test_metrics(self):
        shapes = {}
        for _, scope, m in self.metrics:
            kind = next(k for k in ("gauge", "sum", "histogram") if k in m)
            points = m[kind].get("dataPoints", [])
            shapes.setdefault(m["name"], set()).add((scope.get("name"), m.get("unit", ""), kind,
                                                      m[kind].get("aggregationTemporality"), m[kind].get("isMonotonic"),
                                                      tuple(sorted({k for p in points for k in attrs(p.get("attributes"))}))))
        backend = "github.com/tracewayapp/traceway/backend/v2"
        expect = {
            "traceway.ingest.requests": (backend, "", "sum", 1, True, ("route", "status_class")),
            "traceway.ingest.request.duration_ms": (backend, "", "gauge", None, None, ("route", "status_class")),
            "traceway.ingest.batches": (backend, "", "sum", 1, True, ("signal", "table")),
            "traceway.ingest.logs.received": (backend, "", "sum", 1, True, ()),
            "traceway.ingest.logs.accepted": (backend, "", "sum", 1, True, ()),
            "traceway.admission.wait_ms": (backend, "", "gauge", None, None, ("gate",)),
            "traceway.outbox.pending": (backend, "", "gauge", None, None, ()),
            "traceway.db.pool.open": (backend, "", "gauge", None, None, ("pool",)),
            "traceway.proc.rss_mb": (backend, "", "gauge", None, None, ()),
            "traceway.ingest.in_flight": (backend, "", "gauge", None, None, ()),
            "traceway.ingest.logs.received_30s": (backend, "", "gauge", None, None, ()),
        }
        for name, shape in expect.items():
            self.assertEqual(shapes.get(name), {shape}, name)
        runtime = {n for n, s in shapes.items() if any(x[0] != backend for x in s)}
        self.assertTrue(runtime, "runtime metrics")
        self.assertTrue([n for n in runtime if any(x[1] == "By" for x in shapes[n])], runtime)


class Stores(unittest.TestCase):
    """Statement spans come from whichever stores the server was built for."""

    def test_statements(self):
        sink = Sink()
        databases = json.loads(os.getenv("TEST_DATABASES", "{}"))
        if databases.get("DB_TYPE") == "postgres":
            expected = {("postgresql", "main"), ("clickhouse", databases["CLICKHOUSE_DATABASE"])}
        else:
            expected = {("sqlite", "main"), (os.getenv("TEST_TELEMETRY", "sqlite"), "telemetry")}
        with fresh(MONITORING_TRACEWAY_URL=f"tok-123@127.0.0.1:{sink.port}") as c:
            c.register()
            c.call("POST", "otel/v1/logs", logs(2), token=c.ingest)
            c.query()
            time.sleep(1)
        sink.close()
        spans = [dict(sp, attrs=attrs(sp.get("attributes"))) for _, _, sp in sink.spans]
        statements = [s for s in spans if s.get("kind") == 3]
        self.assertEqual({(s["attrs"]["db.system.name"], s["attrs"]["db.namespace"]) for s in statements}, expected)
        search = next(s for s in spans if s["name"] == "POST /api/logs")
        reads = [s for s in statements if s["traceId"] == search["traceId"]]
        self.assertTrue([s for s in reads if s["attrs"].get("db.collection.name") == "log_records"], reads)
        ingest = next(s for s in spans if s["name"] == "POST /api/otel/v1/logs")
        self.assertEqual([s for s in statements if s["traceId"] == ingest["traceId"]], [])
        for s in statements:
            op, table = s["attrs"]["db.operation.name"], s["attrs"].get("db.collection.name")
            self.assertEqual(s["name"], f"{op} {table}" if table else op)


if __name__ == "__main__":
    unittest.main()
