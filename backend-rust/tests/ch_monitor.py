"""A ClickHouse build reports the store's disks to its monitoring project, one series per replica."""
import base64
import json
import os
from pathlib import Path
import secrets
import tempfile
import time
import unittest
from urllib.request import Request, urlopen

from server import serve

STORE = json.loads(os.getenv("TEST_DATABASES", "{}"))


def clickhouse(sql):
    auth = base64.b64encode(f"{STORE['CLICKHOUSE_USERNAME']}:{STORE['CLICKHOUSE_PASSWORD']}".encode()).decode()
    request = Request(STORE["CLICKHOUSE_HTTP_URL"], (sql + " FORMAT JSONCompact").encode(),
                      {"Authorization": "Basic " + auth})
    with urlopen(request) as r:
        return json.load(r)["data"]


class Reporter(unittest.TestCase):
    def test_disks(self):
        path = Path(self.enterContext(tempfile.TemporaryDirectory()))
        cfg = path / "bootstrap.yml"
        cfg.write_text("""organization: {name: Shop}
users: [{email: test@example.com, role: owner, password: test-1234}]
projects: [{name: Store, token: checkout-1234567}]
""")
        settings = dict(BOOTSTRAP_FILE=str(cfg), OTEL_SERVICE_NAME="self",
                        MONITORING_TRACEWAY_URL="checkout-1234567@http://127.0.0.1:{port}")
        with serve(os.environ["SERVER"], path, secrets.token_hex(32), settings=settings) as c:
            c.token = c.call("POST", "login", dict(email="test@example.com", password="test-1234"))["token"]
            c.project = c.call("GET", "projects")[0]["id"]
            wanted = {"traceway.ch.disk.free_bytes", "traceway.ch.disk.total_bytes", "traceway.ch.disk.used_pcnt",
                      "traceway.ch.parts.active", "traceway.ch.parts.rows", "traceway.ch.merges.running",
                      "traceway.ch.queries.running", "traceway.ch.queries.longest_sec",
                      "traceway.ch.queries.memory_bytes", "traceway.ch.memory.tracking_bytes"}
            for _ in range(150):
                found = {m["name"]: m for m in c.call("GET", "metrics/discover", scoped=True)["metrics"] or []}
                if wanted <= set(found):
                    break
                time.sleep(.2)
            self.assertFalse(wanted - set(found))
            for name in sorted(wanted):
                if ".disk." in name:
                    self.assertEqual(sorted(found[name]["tagKeys"]), ["disk", "replica", "server_name"], name)

            def values(name, key):
                return c.call("GET", f"metrics/discover/tags?name={name}&key={key}", scoped=True)["values"]
            disks = [(host, name) for host, name, total in
                     clickhouse("SELECT hostName(), name, toString(total_space) FROM system.disks")
                     if total not in ("0", str(2**64 - 1)) and not name.startswith("__tmp_internal_")]
            self.assertTrue(disks)
            for name in ["free_bytes", "total_bytes", "used_pcnt"]:
                self.assertEqual(values("traceway.ch.disk." + name, "replica"), sorted({d[0] for d in disks}))
                self.assertEqual(values("traceway.ch.disk." + name, "disk"), sorted({d[1] for d in disks}))
            self.assertEqual(values("traceway.ch.queries.running", "kind"), ["insert", "read"])
            self.assertIn("metric_points", values("traceway.ch.parts.active", "table"))
            now = time.time()
            window = {"from": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(now - 600)),
                      "to": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(now + 60)), "wholeRange": True}
            queries = [dict(name="traceway.ch.disk." + name, aggregation="last", groupBy="replica",
                            tagFilters={"disk": disks[0][1]}) for name in ["free_bytes", "total_bytes", "used_pcnt"]]
            result = c.call("POST", "metrics/query", dict(window, queries=queries), scoped=True)
            text = json.dumps(result)
            self.assertIn(disks[0][0], text)
            self.assertNotIn("error", text.lower())


if __name__ == "__main__":
    unittest.main()
