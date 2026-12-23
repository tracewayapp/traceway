"""PostgreSQL and ClickHouse outages under a running server (tests/storage.py case outage.Outage)."""
from concurrent.futures import ThreadPoolExecutor
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import secrets
import subprocess
import tempfile
import threading
import time
import unittest

from native import frame
from parity_follow import Proxy
from server import Client, logs, serve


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
        directory = self.enterContext(tempfile.TemporaryDirectory())
        self.c = self.enterContext(serve(os.environ["SERVER"], Path(directory), secrets.token_hex(32), settings=overrides))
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

    def test_a_refused_connection_does_not_keep_others_out(self):
        c = self.c
        for _ in range(3):
            self.pg.close()
            c.call("GET", "projects", status=500)
            self.pg.open()
            c.call("GET", "projects")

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


if __name__ == "__main__":
    unittest.main()
