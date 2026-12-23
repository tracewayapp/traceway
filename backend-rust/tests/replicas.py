"""What one replica tells the others on PostgreSQL (tests/storage.py case replicas.Replicas)."""
import json
import os
import subprocess
import threading
import time
import unittest

from server import PAGE, Client, fresh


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
            c.call("PUT", "projects", dict(name="", framework="react"), scoped=True, status=400)
            heard, _ = psql.communicate("SELECT 1;\n", timeout=30)
            lines = [line for line in heard.splitlines() if "notification" in line]
            self.assertEqual([("project" in x.split('"')[1], c.project in x, second in x) for x in lines],
                             [(True, True, False), (True, True, False), (True, False, True), (False, True, False)], heard)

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
            self.assertTrue(write.is_alive())
            other.communicate("ROLLBACK;\n", timeout=20)
            write.join(20)
            self.assertFalse(write.is_alive())


if __name__ == "__main__":
    unittest.main()
