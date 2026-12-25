"""What one replica tells the others on PostgreSQL (tests/storage.py case replicas.Replicas)."""
import json
import os
import secrets
import subprocess
import tempfile
import threading
import time
import unittest
from http.client import HTTPConnection
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

from server import PAGE, Client, fresh, serve


def session():
    s = json.loads(os.environ["TEST_DATABASES"])
    env = dict(PATH=os.environ["PATH"], PGPASSWORD=s["POSTGRES_PASSWORD"], PGHOST=s["POSTGRES_HOST"],
               PGPORT=str(s["POSTGRES_PORT"]), PGUSER=s["POSTGRES_USERNAME"], PGDATABASE=s["POSTGRES_DATABASE"])
    return subprocess.Popen(["psql", "-qAtX"], env=env, text=True, stdin=subprocess.PIPE, stdout=subprocess.PIPE)


@unittest.skipUnless(json.loads(os.getenv("TEST_DATABASES", "{}")).get("DB_TYPE") == "postgres",
                     "needs PostgreSQL (tests/storage.py case)")
class Replicas(unittest.TestCase):
    def test_changes_are_announced(self):
        """Go processes on the same database cache projects and SDK rules until they hear of a change."""
        with fresh() as c:
            c.register()
            ready = c.directory / "ready"
            psql = session()
            psql.stdin.write(f"LISTEN project_cache_changed; LISTEN sdk_config_changed;\n\\! touch {ready}\n")
            psql.stdin.flush()
            for _ in range(200):
                if ready.exists():
                    break
                time.sleep(.05)
            c.call("PUT", "projects", dict(name="Renamed", framework="react"), scoped=True)
            c.call("POST", "projects/source-map-token", {}, scoped=True)
            second = c.call("POST", "projects", dict(name="Second", framework="opentelemetry"), scoped=True, status=201)["id"]
            rule = dict(name="All", enabled=True, conditions={}, settings=dict(schemaVersion=1))
            c.call("POST", "sdk-config/rules", rule, scoped=True, status=201)
            # A refused change announces nothing.
            c.call("PUT", "projects", dict(name="", framework="react"), scoped=True, status=422)
            heard, _ = psql.communicate("SELECT 1;\n", timeout=30)
            lines = [line for line in heard.splitlines() if "notification" in line]
            self.assertEqual([("project" in x.split('"')[1], c.project in x, second in x) for x in lines],
                             [(True, True, False), (True, True, False), (True, False, True), (False, True, False)], heard)

    def test_another_server_migrates(self):
        """The plan of a prepared statement no longer fits once a table has another column."""
        with fresh() as c:
            c.register()
            check = dict(name="Shop", checkType="http", intervalSeconds=3600, timeoutSeconds=3, failureThreshold=2,
                         enabled=False, config=dict(url="https://example.com", method="GET"))
            path = f"synthetics/checks/{c.call('POST', 'synthetics/checks', check, scoped=True, status=201)['id']}"

            def use(name):
                for _ in range(3):
                    self.assertEqual(c.call("GET", "projects")[0]["id"], c.project)
                    c.call("PUT", path, dict(check, name=name), scoped=True)
                    self.assertEqual(c.call("GET", path, scoped=True)["check"]["name"], name)
            use("Before")
            psql = session()
            psql.communicate("ALTER TABLE projects ADD COLUMN later TEXT;"
                             "ALTER TABLE synthetic_checks ADD COLUMN later TEXT;\n", timeout=30)
            self.assertEqual(psql.returncode, 0)
            use("After")

    def test_two_first_starts(self):
        """ClickHouse applies a migration twice unless one server waits for the other. The peer queues first
        for the lock around it: Go lets go of that lock with PostgreSQL still empty."""
        binaries = os.getenv("PEER") or os.environ["SERVER"], os.environ["SERVER"]
        secret, failed = secrets.token_hex(32), []

        def start(binary):
            try:
                with tempfile.TemporaryDirectory() as home, serve(binary, Path(home), secret):
                    pass
            except Exception as e:
                failed.append(f"{binary}: {e}")

        def ask(sql):
            psql.stdin.write(sql + "\n")
            psql.stdin.flush()
            return psql.stdout.readline().strip()

        psql, threads = session(), []
        try:
            ask("SELECT 1 FROM (SELECT pg_advisory_lock(824737010)) l;")
            for queued, binary in enumerate(binaries, 1):
                threads.append(threading.Thread(target=start, args=(binary,)))
                threads[-1].start()
                deadline = time.time() + 30
                while ask("SELECT count(*) FROM pg_locks l JOIN pg_database d ON d.oid=l.database WHERE locktype='advisory'"
                          " AND datname=current_database() AND NOT granted;") != str(queued):
                    self.assertLess(time.time(), deadline, "the servers do not wait for the lock")
                    time.sleep(0.05)
        finally:
            psql.communicate()
            for thread in threads:
                thread.join()
        self.assertEqual(failed, [])

    def test_two_servers_take_the_same_name(self):
        """One of them waits and then refuses, or picks another name."""
        secret = secrets.token_hex(32)
        with (tempfile.TemporaryDirectory() as one, tempfile.TemporaryDirectory() as two,
              serve(os.environ["SERVER"], Path(one), secret) as a, serve(os.environ["SERVER"], Path(two), secret) as b):
            org = a.register()["organizations"][0]["id"]
            check = dict(name="Shop", checkType="http", intervalSeconds=3600, timeoutSeconds=3, enabled=False,
                         failureThreshold=2, config=dict(url="https://example.invalid"))
            check = a.call("POST", "synthetics/checks", check, scoped=True, status=201)["id"]
            page = a.call("POST", f"organizations/{org}/status-pages", dict(name="S", slug="shop", checkIds=[check]), status=201)
            incidents = f"organizations/{org}/status-pages/{page['id']}/incidents"

            def together(path, *bodies):
                barrier, statuses = threading.Barrier(2), [0, 0]

                def send(i, c):
                    conn = HTTPConnection("127.0.0.1", c.conn.port, timeout=30)
                    barrier.wait()
                    conn.request("POST", f"/api/{path}?projectId={a.project}", json.dumps(bodies[i]),
                                 {"Content-Type": "application/json", "Authorization": "Bearer " + a.token})
                    statuses[i] = conn.getresponse().status
                    conn.close()
                threads = [threading.Thread(target=send, args=pair) for pair in enumerate([a, b])]
                for thread in threads:
                    thread.start()
                for thread in threads:
                    thread.join()
                return tuple(sorted(statuses))
            seen = {"dashboard": set(), "project": set(), "import": set(), "post-mortem": set()}
            for n in range(15):
                board = dict(name=f"D{n}", organizationId=org)
                seen["dashboard"].add(together("dashboards", board, board))
                seen["project"].add(together("projects", *(dict(name=f"P{n}{x}", framework="react") for x in "ab")))
                document = dict(organizationId=org, data=dict(name=f"I{n}", schemaVersion=1, widgets=[]))
                seen["import"].add(together("dashboards/import", document, document))
                incident = a.call("POST", incidents, dict(title="Down"), status=201)["id"]
                post_mortem = dict(title="Why", incidentId=incident)
                seen["post-mortem"].add(together("post-mortems", post_mortem, post_mortem))
            self.assertEqual(seen, {"dashboard": {(201, 422)}, "project": {(201, 201)}, "import": {(201, 201)},
                                    "post-mortem": {(201, 422)}})

    def test_pages_open_while_another_server_locks_a_row(self):
        """A write that waits for the row must not hold up what only reads."""
        with fresh() as c:
            org = c.register()["organizations"][0]["id"]
            path = f'saved-filters/{c.call("POST", "saved-filters", dict(page="logs", name="Slow", query="search=a"), scoped=True, status=201)["id"]}'
            other = session()
            self.addCleanup(other.communicate)
            other.stdin.write("BEGIN; SELECT 'locked' FROM saved_filters FOR UPDATE;\n")
            other.stdin.flush()
            self.assertEqual(other.stdout.readline().strip(), "locked")
            writer = Client(c.conn.port)
            writer.token, writer.project = c.token, c.project
            self.addCleanup(writer.conn.close)
            write = threading.Thread(target=writer.call, args=("PUT", path, dict(name="Slower")), kwargs=dict(scoped=True))
            write.start()
            time.sleep(.5)
            self.assertTrue(write.is_alive())
            reads = [("GET", p, None) for p in (
                "dashboards", "saved-filters?page=logs", "slos", "post-mortems", "me/preferences",
                "me/invitations", "contact-methods", "pages/open-count", "escalation-policies",
                *(f"organizations/{org}/{p}" for p in ("settings", "members", "invitations", "teams", "schedules",
                                                       "oncall/now", "incidents", "status-pages", "overview/monitors")))]
            reads += [("POST", "pages", PAGE), ("POST", f"organizations/{org}/overview/pages", PAGE)]
            c.conn.timeout = 5
            started = time.monotonic()
            for method, p, body in reads:
                with self.subTest(path=p):
                    c.call(method, p, body, scoped=True)
            self.assertLess(time.monotonic() - started, 4)
            other.communicate("ROLLBACK;\n", timeout=20)
            write.join(20)
            self.assertFalse(write.is_alive())

    def test_two_servers_report_an_alert_once(self):
        """Both evaluate every rule."""
        target = ThreadingHTTPServer(("127.0.0.1", 0), Hook)
        target.got = []
        threading.Thread(target=target.serve_forever, args=(.01,), daemon=True).start()
        self.addCleanup(target.server_close)
        self.addCleanup(target.shutdown)
        secret = secrets.token_hex(32)
        poll = dict(NOTIFICATION_POLL_SECONDS="5", ALLOW_PRIVATE_NOTIFICATION_TARGETS="true")
        peer = os.getenv("PEER") or os.environ["SERVER"]
        with (tempfile.TemporaryDirectory() as one, tempfile.TemporaryDirectory() as two,
              serve(os.environ["SERVER"], Path(one), secret, settings=poll) as a, serve(peer, Path(two), secret, settings=poll)):
            a.register()
            channel = a.call("POST", "notification-channels", dict(name="Hook", channelType="webhook", config=dict(
                url=f"http://127.0.0.1:{target.server_port}/")), scoped=True, status=201)
            for i in range(3):
                a.call("POST", "notification-rules", dict(name=f"Errors {i}", ruleType="error_count_threshold", cooldownMinutes=60,
                    config=dict(thresholdCount=2, windowMinutes=10), channelId=channel["id"]), scoped=True, status=201)
            now = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
            a.call("POST", "report", dict(collectionFrames=[dict(stackTraces=[
                dict(stackTrace="Error: x", recordedAt=now, attributes={})] * 5)]), token=a.ingest)
            time.sleep(14)
            self.assertEqual(len(target.got), 3, target.got)


class Hook(BaseHTTPRequestHandler):
    def do_POST(self):
        self.server.got.append(self.rfile.read(int(self.headers["Content-Length"])))
        self.send_response(200)
        self.end_headers()

    def log_message(self, *_):
        pass


if __name__ == "__main__":
    unittest.main()
