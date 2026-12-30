"""What one replica tells the others on PostgreSQL (tests/storage.py case replicas.Replicas)."""
import json
import os
import secrets
import subprocess
import tempfile
import threading
import time
import unittest
from uuid import uuid4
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

    def two(self, **settings):
        """Two servers on the same databases, the second one of PEER, and where their alerts arrive."""
        target = self.enterContext(ThreadingHTTPServer(("127.0.0.1", 0), Hook))
        target.got = []
        threading.Thread(target=target.serve_forever, args=(.01,), daemon=True).start()
        self.addCleanup(target.shutdown)
        secret = secrets.token_hex(32)
        settings = dict(NOTIFICATION_POLL_SECONDS="5", ALLOW_PRIVATE_NOTIFICATION_TARGETS="true", **settings)
        servers = [self.enterContext(serve(binary, Path(self.enterContext(tempfile.TemporaryDirectory())), secret, settings=settings))
                   for binary in (os.environ["SERVER"], os.getenv("PEER") or os.environ["SERVER"])]
        a, b = servers
        a.register()
        b.token, b.project, b.ingest = a.token, a.project, a.ingest
        self.channel = a.call("POST", "notification-channels", dict(name="Hook", channelType="webhook", config=dict(
            url=f"http://127.0.0.1:{target.server_port}/")), scoped=True, status=201)["id"]
        return a, b, target.got

    def rule(self, c, kind, **config):
        return c.call("POST", "notification-rules", dict(name=kind, ruleType=kind, cooldownMinutes=60, config=config,
                      channelId=self.channel), scoped=True, status=201)["id"]

    def sql(self, statement):
        psql = session()
        answer, _ = psql.communicate(statement + "\n", timeout=30)
        self.assertEqual(psql.returncode, 0)
        return answer.splitlines()

    def test_an_error_two_servers_receive_alerts_once(self):
        """Each has its own uploads, so only the database can tell that the other one alerted."""
        a, b, got = self.two()
        self.rule(a, "new_error")
        def fail(c, name):
            now = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
            trace = dict(stackTrace=f"{name}Error: boom\n  at {name}.go:1", recordedAt=now, attributes={})
            c.call("POST", "report", dict(collectionFrames=[dict(stackTraces=[trace])]), token=c.ingest)
        names = ["Alpha", "Bravo", "Delta", "Echo", "Kilo", "Lima", "Oscar", "Tango"]
        for name in names:
            both = [threading.Thread(target=fail, args=(c, name)) for c in (a, b)]
            for thread in both:
                thread.start()
            for thread in both:
                thread.join()
        time.sleep(8)
        texts = [body.decode() for body in got]
        self.assertEqual({name: sum(name + "Error" in text for text in texts) for name in names}, dict.fromkeys(names, 1))
        # Both name a cooldown the same way, or the other one would not find it.
        keys = self.sql("SELECT dedup_key FROM notification_rule_cooldowns;")
        self.assertEqual(len(keys), len(names))
        for key in keys:
            self.assertRegex(key, r"^1\|1:[0-9a-f]{16}$")

    def test_two_servers_report_an_impact_once(self):
        """What a rule reported is in the database: an endpoint that reaches the level alerts once, all that
        do so at once in one go, and those that were there before the rule not at all."""
        a, _, got = self.two()
        def failing(*endpoints):
            at = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(time.time() - 7200))
            traces = [dict(id=str(uuid4()), endpoint=endpoint, duration=20_000_000, statusCode=500, recordedAt=at,
                           isTask=False) for endpoint in endpoints for _ in range(60)]
            a.call("POST", "report", dict(collectionFrames=[dict(traces=traces)]), token=a.ingest)
        failing("GET /old")
        rule = self.rule(a, "impact_score_critical", minRequests=50)
        time.sleep(12)
        self.assertEqual(got, [])
        self.assertEqual(self.sql(f"SELECT detail FROM notification_rule_states WHERE rule_id={rule};"), ['{"endpoints":["GET /old"]}'])
        failing("GET /new", "GET /other")
        # An earlier reading of the impacts serves for 30 seconds.
        deadline = time.time() + 50
        while len(got) < 2 and time.time() < deadline:
            time.sleep(.5)
        time.sleep(12)
        subjects = sorted(json.loads(body)["subject"] for body in got)
        self.assertEqual(subjects, [f"[Orders] Endpoint GET /{name} impact became critical" for name in ("new", "other")])
        self.assertEqual(self.sql("SELECT dedup_key FROM notification_rule_cooldowns;"), [f"{rule}|"])

    def test_two_servers_report_an_objective_once(self):
        """An alert and its recovery: whoever changes the state of the rule tells of it."""
        from native import frame
        a, _, got = self.two(SLO_POLL_SECONDS="5")
        a.call("POST", "report", frame(), token=a.ingest)
        data = dict(name="API", windowDays=7, sliKind="endpoint", sliConfig=dict(good="availability"), targetPercent=95)
        a.call("POST", "slos", data, scoped=True, status=201)
        self.rule(a, "slo_burn_rate", sloId=1, longWindowMinutes=60, shortWindowMinutes=30, burnRateThreshold=4)
        def subjects(count):
            deadline = time.time() + 40
            while len(got) < count and time.time() < deadline:
                time.sleep(.2)
            time.sleep(11)
            return [json.loads(body)["subject"] for body in got]
        self.assertEqual(subjects(1), ['[Orders] SLO "API" burn rate 10.0x'])
        a.call("PUT", "slos/1", dict(data, enabled=False), scoped=True)
        self.assertEqual(subjects(2)[1:], ['[Orders] SLO "API" recovered'])

    def test_a_monitor_is_deleted_while_it_is_scheduled(self):
        """The scheduler inserts a run and then updates the monitor. A deletion in between waits for that:
        if it let the scheduler wait instead, both would wait for each other."""
        for c in self.two()[:2]:
            check = c.call("POST", "synthetics/checks", dict(name="Shop", checkType="http", intervalSeconds=3600, timeoutSeconds=3,
                enabled=False, failureThreshold=2, config=dict(url="https://example.invalid")), scoped=True, status=201)["id"]
            scheduler = session()
            scheduler.stdin.write(f"""BEGIN; INSERT INTO check_runs(check_id,project_id,check_type,scheduled_for,expires_at,created_at)
                SELECT id,project_id,check_type,now(),now(),now() FROM synthetic_checks WHERE id={check}; SELECT 'inserted';\n""")
            scheduler.stdin.flush()
            self.assertEqual(scheduler.stdout.readline().strip(), "inserted")
            deletion = threading.Thread(target=c.call, args=("DELETE", f"synthetics/checks/{check}"), kwargs=dict(scoped=True))
            deletion.start()
            time.sleep(1)
            self.assertTrue(deletion.is_alive())
            out, _ = scheduler.communicate(f"UPDATE synthetic_checks SET next_run_at=now() WHERE id={check}; COMMIT; SELECT 'done';\n", timeout=20)
            self.assertEqual(out.strip(), "done")
            deletion.join(20)
            self.assertFalse(deletion.is_alive())
            self.assertEqual(self.sql(f"SELECT count(*) FROM synthetic_checks WHERE id={check};"), ["0"])

    def test_an_edit_starts_the_cooldown_over(self):
        """On every server: the other one hears of an edit only from the database."""
        a, b, got = self.two()
        rule = self.rule(a, "error_count_threshold", thresholdCount=0)
        def alerts(count):
            deadline = time.time() + 15
            while len(got) < count and time.time() < deadline:
                time.sleep(.2)
            time.sleep(6)
            return len(got)
        self.assertEqual(alerts(1), 1)
        self.assertEqual(self.sql("SELECT count(*) FROM notification_rule_cooldowns;"), ["1"])
        # Snoozing and switching off and on again do not.
        b.call("POST", f"notification-rules/{rule}/toggle", dict(enabled=False), scoped=True)
        b.call("POST", f"notification-rules/{rule}/toggle", dict(enabled=True), scoped=True)
        self.assertEqual(alerts(2), 1)
        for c in (a, b):
            stored = c.call("GET", "notification-rules", scoped=True)["rules"][0]
            body = {key: stored[key] for key in ("name", "ruleType", "channelId", "cooldownMinutes")}
            config = dict(stored["config"], windowMinutes=stored["config"].get("windowMinutes", 10) + 1)
            before = len(got)
            c.call("PUT", f"notification-rules/{rule}", dict(body, config=config), scoped=True)
            self.assertEqual(alerts(before + 1), before + 1)
        c.call("DELETE", f"notification-rules/{rule}", scoped=True)
        self.assertEqual(self.sql("SELECT count(*) FROM notification_rule_cooldowns;"), ["0"])


class Hook(BaseHTTPRequestHandler):
    def do_POST(self):
        self.server.got.append(self.rfile.read(int(self.headers["Content-Length"])))
        self.send_response(200)
        self.end_headers()

    def log_message(self, *_):
        pass


if __name__ == "__main__":
    unittest.main()
