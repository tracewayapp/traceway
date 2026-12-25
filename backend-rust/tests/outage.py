"""PostgreSQL and ClickHouse outages under a running server (tests/storage.py case outage.Outage)."""
from concurrent.futures import ThreadPoolExecutor
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import resource
import secrets
import subprocess
import tempfile
import threading
import time
import unittest
from datetime import datetime, timedelta, timezone
from urllib.parse import urlencode
import uuid

from native import frame
from otlp_sink import Sink
from parity_follow import Proxy
from server import Client, logs, serve


PNG = b"\x89PNG\r\n\x1a\n" + bytes(64)
# A name server that takes its time for *.slow.test.
NAMES = """
#define _GNU_SOURCE
#include <dlfcn.h>
#include <netdb.h>
#include <string.h>
#include <unistd.h>
int getaddrinfo(const char *name, const char *service, const struct addrinfo *hints, struct addrinfo **out) {
    int (*real)(const char *, const char *, const struct addrinfo *, struct addrinfo **) = dlsym(RTLD_NEXT, "getaddrinfo");
    size_t n = name ? strlen(name) : 0;
    if (n > 10 && !strcmp(name + n - 10, ".slow.test")) {
        sleep(2);
        name = "203.0.113.7";
    }
    return real(name, service, hints, out);
}
"""


def gauge(name):
    return dict(resourceMetrics=[dict(scopeMetrics=[dict(metrics=[dict(name=name, unit="1", gauge=dict(
        dataPoints=[dict(timeUnixNano=str(time.time_ns()), asDouble=1.5)]))])])])


@unittest.skipUnless(json.loads(os.getenv("TEST_DATABASES", "{}")).get("DB_TYPE") == "postgres",
                     "needs PostgreSQL and ClickHouse (tests/storage.py case)")
class Outage(unittest.TestCase):
    def setUp(self):
        settings = json.loads(os.environ["TEST_DATABASES"])
        self.pg = Proxy(settings["POSTGRES_PORT"])
        self.http = Proxy(settings["CLICKHOUSE_HTTP_URL"].rsplit(":", 1)[1])
        overrides = dict(POSTGRES_PORT=str(self.pg.port), CLICKHOUSE_HTTP_URL=f"http://127.0.0.1:{self.http.port}")
        self.secret = secrets.token_hex(32)
        directory = self.enterContext(tempfile.TemporaryDirectory())
        self.c = self.enterContext(serve(os.environ["SERVER"], Path(directory), self.secret, settings=overrides))
        self.c.register()

    def tearDown(self):
        self.http.hold.set()

    def other(self):
        c = Client(self.c.conn.port)
        c.token, c.project, c.ingest = self.c.token, self.c.project, self.c.ingest
        self.addCleanup(c.conn.close)
        return c

    def test_sessions_come_back(self):
        c = self.c
        for path, body in (("otel/v1/logs", logs(1)), ("otel/v1/metrics", gauge("before.outage")), ("report", frame())):
            c.call("POST", path, body, token=c.ingest)
        everyone = [self.other() for _ in range(16)]
        with ThreadPoolExecutor(16) as pool:
            list(pool.map(lambda o: o.call("GET", "projects"), everyone))
        # Every session dies and the server is back at once: no request may see it.
        self.pg.close()
        self.pg.open()
        with ThreadPoolExecutor(16) as pool:
            list(pool.map(lambda o: o.call("GET", "projects"), everyone))
        c.call("POST", "saved-filters", dict(page="logs", name="after", query="search=b"), scoped=True, status=201)

        self.pg.close()
        started = time.monotonic()
        c.call("GET", "projects", status=500)
        # The project of a known token is remembered, so its telemetry is still taken.
        c.call("POST", "otel/v1/logs", logs(3), token=c.ingest)
        c.call("POST", "otel/v1/metrics", gauge("during.outage"), token=c.ingest)
        c.call("POST", "report", frame(), token=c.ingest)
        c.call("POST", "otel/v1/logs", logs(1), token="unknown", status=503)
        self.assertTrue(c.last_headers["Retry-After"])
        self.assertLess(time.monotonic() - started, 5)

        self.pg.open()
        for _ in range(50):
            try:
                c.call("GET", "projects")
                break
            except AssertionError:
                time.sleep(.1)
        c.call("POST", "otel/v1/logs", logs(1), token="unknown", status=401)
        c.call("DELETE", "saved-filters/1", scoped=True)
        self.assertGreaterEqual(len(c.query()["data"]), 3)
        # A name first seen while the registry was down is registered by the next upload.
        c.call("POST", "otel/v1/metrics", gauge("during.outage"), token=c.ingest)
        found = json.dumps(c.call("GET", "metrics/discover", scoped=True))
        self.assertIn("during.outage", found)

    def test_a_moment_without_clickhouse_loses_no_insert(self):
        """A native report gets 500 when an insert fails, so a blip must not reach the client."""
        for _ in range(5):
            self.c.call("POST", "report", frame(), token=self.c.ingest)
            self.http.close()
            # Rows written to a connection as it closes may have arrived, so those are not sent again.
            time.sleep(.02)
            threading.Timer(.06, self.http.open).start()
            self.c.call("POST", "report", frame(), token=self.c.ingest)
            time.sleep(.2)

    def test_a_slow_insert_holds_up_nobody(self):
        c = self.c
        uploads = [self.other() for _ in range(8)]
        for o in uploads:
            o.conn.timeout = 60
        c.call("POST", "otel/v1/metrics", gauge("warm"), token=c.ingest)
        self.http.hold.clear()
        threads = [threading.Thread(target=o.call, args=("POST", "otel/v1/metrics", gauge(f"slow.{i}")),
                                    kwargs=dict(token=c.ingest)) for i, o in enumerate(uploads)]
        for t in threads:
            t.start()
        time.sleep(1)
        started = time.monotonic()
        for i in range(20):
            c.call("GET", "projects")
            c.call("POST", "saved-filters", dict(page="logs", name=f"filter {i}", query="search=a"), scoped=True, status=201)
        self.assertLess(time.monotonic() - started, 2)
        self.assertTrue(all(t.is_alive() for t in threads))
        self.http.hold.set()
        for t in threads:
            t.join(30)
        found = json.dumps(c.call("GET", "metrics/discover", scoped=True))
        for i in range(8):
            self.assertIn(f"slow.{i}", found)

    def test_a_session_that_dies_under_a_statement(self):
        c = self.c
        everyone = [self.other() for _ in range(16)]

        def warm():
            with ThreadPoolExecutor(16) as pool:
                list(pool.map(lambda o: o.call("GET", "projects"), everyone))
        saved = dict(page="logs", name="once", query="search=a")
        warm()
        self.pg.doom()
        c.call("GET", "projects")
        self.pg.doom()
        c.call("POST", "saved-filters", saved, scoped=True, status=201)
        # The server may have run a write whose session is lost, so nobody sends that one again.
        self.pg.doom(b"INSERT INTO saved_filters")
        c.call("POST", "saved-filters", dict(saved, name="lost"), scoped=True, status=500)
        self.pg.doomed = {}
        self.assertEqual([f["name"] for f in c.call("GET", "saved-filters?page=logs", scoped=True)["data"]], ["once"])

    def test_a_repeated_statement_is_prepared(self):
        c = self.c
        for _ in range(3):
            c.call("GET", "projects")
        sessions = len(self.pg.sockets)
        # A session is lost as soon as it sends the text of the statement again.
        self.pg.doom(b"FROM projects p")
        for _ in range(5):
            c.call("GET", "projects")
        self.assertEqual(len(self.pg.sockets), sessions)
        # A new session knows none of them.
        self.pg.doom()
        for _ in range(5):
            c.call("GET", "projects")
        self.assertGreater(len(self.pg.sockets), sessions)

    def test_a_refused_connection_does_not_keep_others_out(self):
        c = self.c
        for _ in range(3):
            self.pg.close()
            c.call("GET", "projects", status=500)
            self.pg.open()
            c.call("GET", "projects")

    def test_a_page_that_reads_clickhouse_twice(self):
        end = datetime.now(timezone.utc)
        window = urlencode({"from": (end - timedelta(hours=1)).isoformat(), "to": end.isoformat()})
        path = f"sessions/{uuid.uuid4()}/timeline?{window}"
        self.c.call("GET", path, scoped=True)
        everyone = [self.other() for _ in range(100)]
        self.http.hold.clear()
        with ThreadPoolExecutor(100) as pool:
            pages = [pool.submit(o.call, "GET", path, scoped=True) for o in everyone]
            time.sleep(2)
            self.http.hold.set()
            started = time.monotonic()
            for page in pages:
                page.result()
        self.assertLess(time.monotonic() - started, 8)

    @unittest.skipIf(os.geteuid() == 0, "root starts as many threads as it likes")
    def test_an_upload_without_a_thread_to_spare(self):
        c = self.c
        trace, now = secrets.token_hex(16), time.time_ns()

        def span(name, parent, kind, **attributes):
            return dict(traceId=trace, spanId=secrets.token_hex(8), parentSpanId=parent, name=name, kind=kind,
                        startTimeUnixNano=str(now), endTimeUnixNano=str(now + 10**6),
                        attributes=[dict(key=k.replace("_", ".", 1), value=dict(stringValue=v)) for k, v in attributes.items()])
        root = span("GET /orders", "", 2, http_route="/orders") | dict(events=[dict(name="exception", timeUnixNano=str(now),
            attributes=[dict(key="exception.type", value=dict(stringValue="Boom"))])])
        root["attributes"].append(dict(key="http.request.method", value=dict(stringValue="GET")))
        call = span("chat", root["spanId"], 3, input_value="question", output_value="answer")
        call["attributes"] += [dict(key="openinference.span.kind", value=dict(stringValue="LLM"))]
        for _ in range(3):
            c.call("GET", "projects")
        self.addCleanup(resource.prlimit, c.pid, resource.RLIMIT_NPROC, resource.prlimit(c.pid, resource.RLIMIT_NPROC))
        resource.prlimit(c.pid, resource.RLIMIT_NPROC, (0, resource.prlimit(c.pid, resource.RLIMIT_NPROC)[1]))
        c.call("POST", "otel/v1/traces", dict(resourceSpans=[dict(scopeSpans=[dict(spans=[root, call])])]), token=c.ingest)
        at = datetime.fromtimestamp(now / 1e9, timezone.utc)
        window = dict(fromDate=(at - timedelta(hours=1)).isoformat(), toDate=(at + timedelta(hours=1)).isoformat(),
                      pagination=dict(page=1, pageSize=10))
        for path in ("endpoints", "ai-traces/grouped", "exception-stack-traces"):
            body = window | (dict(orderBy="last_seen", searchType="all") if path.startswith("exc") else {})
            self.assertEqual(c.call("POST", path, body, scoped=True)["pagination"]["total"], 1, path)

    def test_a_slow_service_holds_up_no_write(self):
        class Bucket(BaseHTTPRequestHandler):
            def do_PUT(self):
                self.rfile.read(int(self.headers["Content-Length"]))
                time.sleep(2)
                self.send_response(200)
                self.send_header("Content-Length", "0")
                self.end_headers()

            def do_GET(self):
                time.sleep(2)
                self.send_response(200)
                self.send_header("Content-Length", str(len(PNG)))
                self.end_headers()
                self.wfile.write(PNG)

            def log_message(self, *_):
                pass
        bucket = self.enterContext(ThreadingHTTPServer(("127.0.0.1", 0), Bucket))
        threading.Thread(target=bucket.serve_forever, daemon=True).start()
        self.addCleanup(bucket.shutdown)
        directory = Path(self.enterContext(tempfile.TemporaryDirectory()))
        (directory / "names.c").write_text(NAMES)
        subprocess.run(["cc", "-shared", "-fPIC", "-o", "names.so", "names.c"], cwd=directory, check=True)
        c = self.enterContext(serve(os.environ["SERVER"], directory, self.secret, settings=dict(
            LD_PRELOAD=str(directory / "names.so"), SYNTHETICS_ALLOW_PRIVATE_TARGETS="false", STORAGE_TYPE="s3",
            S3_BUCKET="artifacts", S3_REGION="us-east-1", S3_ACCESS_KEY="local-fixture", S3_SECRET_KEY="synthetic-secret",
            S3_ENDPOINT=f"http://127.0.0.1:{bucket.server_port}")))
        c.token, c.project = self.c.token, self.c.project
        org = c.call("GET", "projects")[0]["organizationId"]
        pages = f"organizations/{org}/status-pages"
        check = dict(name="Shop", checkType="tcp", enabled=False, intervalSeconds=60, timeoutSeconds=5, failureThreshold=1,
                     config=dict(host="shop.slow.test", port=443))
        shown = c.call("POST", "synthetics/checks", check, scoped=True, status=201)["id"]
        page = c.call("POST", pages, dict(name="Shop", slug="shop", isPublic=True, checkIds=[shown]), status=201)["id"]
        slow = [("POST", f"{pages}/{page}/logo", PNG, 200),
                ("POST", "contact-methods", dict(methodType="slack", config=dict(webhookUrl="https://hooks.slow.test/x")), 201),
                ("POST", "synthetics/checks", dict(check, checkType="http", config=dict(url="https://shop.slow.test/")), 201)]

        def client():
            other = Client(c.conn.port)
            other.token, other.project = c.token, c.project
            self.addCleanup(other.conn.close)
            return other
        with ThreadPoolExecutor(40) as pool:
            for i, (method, path, body, status) in enumerate(slow):
                started = time.monotonic()
                answer = pool.submit(client().call, method, path, body, status=status, scoped=True)
                time.sleep(.5)
                asked = time.monotonic()
                c.call("POST", "saved-filters", dict(page="logs", name=f"during {i}", query="search=b"), scoped=True, status=201)
                self.assertLess(time.monotonic() - asked, 1, path)
                answer.result()
                self.assertGreater(time.monotonic() - started, 1.9, path)
            logos = [pool.submit(client().call, "GET", "status/shop/logo") for _ in range(30)]
            time.sleep(.5)
            asked = time.monotonic()
            c.call("GET", "projects")
            self.assertLess(time.monotonic() - asked, 1)
            for logo in logos:
                logo.result()

    def psql(self, sql):
        """A session of its own that runs `sql` and stays in its transaction until closed."""
        s = json.loads(os.environ["TEST_DATABASES"])
        env = dict(PATH=os.environ["PATH"], PGPASSWORD=s["POSTGRES_PASSWORD"], PGHOST=s["POSTGRES_HOST"],
                   PGPORT=str(s["POSTGRES_PORT"]), PGUSER=s["POSTGRES_USERNAME"], PGDATABASE=s["POSTGRES_DATABASE"])
        p = subprocess.Popen(["psql", "-qAtX"], env=env, text=True, stdin=subprocess.PIPE, stdout=subprocess.PIPE)
        p.stdin.write(sql + "\n\\echo ready\n")
        p.stdin.flush()
        self.assertEqual(p.stdout.readline().strip(), "ready")
        self.addCleanup(p.kill)
        return p

    def uploads(self):
        """What 40 senders of a known project get while the main database is stuck, and the longest wait."""
        def send(o):
            o.conn.timeout = 60
            started = time.monotonic()
            f = frame()
            f["collectionFrames"][0]["metrics"][0]["name"] = f"stuck.{secrets.token_hex(3)}"
            f["collectionFrames"][0]["stackTraces"][0]["stackTrace"] = f"E{secrets.token_hex(4)}Error: boom"
            o.call("POST", "otel/v1/logs", logs(1), token=o.ingest)
            o.call("POST", "report", f, token=o.ingest)
            return time.monotonic() - started
        with ThreadPoolExecutor(40) as pool:
            return max(pool.map(send, [self.other() for _ in range(40)]))

    def test_uploads_outlive_a_stuck_database(self):
        """A database that does not answer is not one that refuses: nothing fails until somebody gives up."""
        c = self.c
        c.call("POST", "otel/v1/logs", logs(1), token=c.ingest)
        c.call("POST", "report", frame(), token=c.ingest)
        lock = self.psql("BEGIN; LOCK TABLE projects IN ACCESS EXCLUSIVE MODE;")
        self.assertLess(self.uploads(), 10)
        lock.communicate("ROLLBACK;\n", timeout=20)
        c.call("GET", "projects")

        self.pg.hold.clear()
        try:
            waited = self.uploads()
        finally:
            self.pg.hold.set()
        self.assertLess(waited, 15)

    def test_pages_answer_while_clickhouse_does_not(self):
        c = self.c
        self.http.hold.clear()
        readers = [self.other() for _ in range(600)]

        def read(o):
            o.conn.timeout = 60
            try:
                o.query()
            except (AssertionError, OSError):
                pass
        threads = [threading.Thread(target=read, args=(o,), daemon=True) for o in readers]
        for t in threads:
            t.start()
        time.sleep(3)
        started = time.monotonic()
        c.call("GET", "projects")
        c.call("POST", "saved-filters", dict(page="logs", name="meanwhile", query="search=a"), scoped=True, status=201)
        self.assertLess(time.monotonic() - started, 2)
        # Like Go's pool, a read that finds every connection busy gives up after 10 seconds.
        time.sleep(12)
        self.assertLessEqual(sum(t.is_alive() for t in threads), 64)
        self.http.hold.set()
        for t in threads:
            t.join(30)

    def test_an_exception_after_the_status_is_no_success(self):
        class Late(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def do_POST(self):
                self.rfile.read(int(self.headers["Content-Length"]))
                body = b"Code: 241. DB::Exception: Memory limit exceeded. (MEMORY_LIMIT_EXCEEDED)"
                self.send_response(200)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, *_):
                pass
        c = self.c
        c.call("POST", "otel/v1/logs", logs(1), token=c.ingest)
        fake = ThreadingHTTPServer(("127.0.0.1", 0), Late)
        threading.Thread(target=fake.serve_forever, daemon=True).start()
        self.addCleanup(fake.shutdown)
        self.http.close()
        self.http.upstream = fake.server_port
        self.http.open()
        c.call("POST", "otel/v1/logs", logs(1), token=c.ingest, status=503)
        self.assertTrue(c.last_headers["Retry-After"])

    def test_a_deleted_rule_and_a_new_error(self):
        """Deleting a rule clears its cooldowns while alerts are being written for it."""
        c = self.c
        channel = c.call("POST", "notification-channels", dict(name="Hook", channelType="webhook",
            config=dict(url="http://127.0.0.1:9/")), scoped=True, status=201)
        stop = threading.Event()

        def report(o):
            while not stop.is_set():
                f = frame()
                f["collectionFrames"][0]["stackTraces"] = [dict(
                    stackTrace=f"E{secrets.token_hex(4)}Error: boom\n  at a.go:1", recordedAt=time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
                    attributes={}, isMessage=False, isTask=False)]
                o.call("POST", "report", f, token=o.ingest)
        threads = [threading.Thread(target=report, args=(self.other(),), daemon=True) for _ in range(4)]
        for t in threads:
            t.start()
        for i in range(25):
            rule = c.call("POST", "notification-rules", dict(name=f"New {i}", channelId=channel["id"], ruleType="new_error",
                          config={}, cooldownMinutes=1), scoped=True, status=201)
            time.sleep(.03)
            c.call("DELETE", f"notification-rules/{rule['id']}", scoped=True)
        stop.set()
        for t in threads:
            t.join(20)
        self.assertFalse(any(t.is_alive() for t in threads))

    def test_an_outage_is_reported_in_a_few_words(self):
        """The workers fail over and over while PostgreSQL is away."""
        sink = Sink()
        self.addCleanup(sink.close)
        settings = json.loads(os.environ["TEST_DATABASES"])
        pg = Proxy(settings["POSTGRES_PORT"])
        overrides = dict(POSTGRES_PORT=str(pg.port), MONITORING_TRACEWAY_URL=f"token@http://127.0.0.1:{sink.port}/api/report")
        with tempfile.TemporaryDirectory() as home, serve(os.environ["SERVER"], Path(home), self.secret, settings=overrides):
            time.sleep(6)
            pg.close()
            time.sleep(10)
            pg.open()
            time.sleep(7)
        exceptions = sum(str(item).count("exception.stacktrace") for item in sink.spans + sink.logs)
        self.assertLess(exceptions, 30)


if __name__ == "__main__":
    unittest.main()
