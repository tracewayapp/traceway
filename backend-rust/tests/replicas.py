"""What one replica tells the others on PostgreSQL (tests/storage.py case replicas.Replicas)."""
import json
import os
import subprocess
import time
import unittest

from server import fresh


@unittest.skipUnless(json.loads(os.getenv("TEST_DATABASES", "{}")).get("DB_TYPE") == "postgres",
                     "needs PostgreSQL (tests/storage.py case)")
class Replicas(unittest.TestCase):
    def test_changes_are_announced(self):
        """Go processes on the same database cache projects and SDK rules until they hear of a change."""
        s = json.loads(os.environ["TEST_DATABASES"])
        env = dict(PATH=os.environ["PATH"], PGPASSWORD=s["POSTGRES_PASSWORD"], PGHOST=s["POSTGRES_HOST"],
                   PGPORT=str(s["POSTGRES_PORT"]), PGUSER=s["POSTGRES_USERNAME"], PGDATABASE=s["POSTGRES_DATABASE"])
        with fresh() as c:
            c.register()
            ready = c.directory / "ready"
            psql = subprocess.Popen(["psql", "-qAtX"], env=env, text=True, stdin=subprocess.PIPE, stdout=subprocess.PIPE)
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


if __name__ == "__main__":
    unittest.main()
