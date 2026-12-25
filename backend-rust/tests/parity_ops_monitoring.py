"""Self-monitoring reports Go's operational gauges and background task spans."""
import os
from pathlib import Path
import secrets
import sqlite3
import tempfile
import time
import unittest
from contextlib import closing

from server import SQLITE_TELEMETRY, serve

GAUGES = {
    "traceway.outbox.pending", "traceway.outbox.sending", "traceway.outbox.oldest_pending_sec",
    "traceway.outbox.failed_rows", "traceway.outbox.sent.delta", "traceway.outbox.terminal_failures.delta",
    "traceway.synthetics.queued", "traceway.synthetics.claimed", "traceway.synthetics.oldest_queued_sec",
    "traceway.synthetics.checks_down", "traceway.synthetics.runners_online",
    "traceway.synthetics.executed.delta", "traceway.synthetics.missed.delta",
    "traceway.recordings.queue_depth", "traceway.recordings.in_flight", "traceway.recordings.uploaded.delta",
    "traceway.recordings.dropped.delta", "traceway.recordings.failed.delta",
    "traceway.client_metrics.requests.delta", "traceway.client_metrics.observations.delta",
    "traceway.client_metrics.cells", "traceway.client_metrics.flush_ms",
    "traceway.slo.enabled", "traceway.slo.stale", "traceway.slo.max_staleness_sec",
    "traceway.slo.backfill_pending", "traceway.slo.shards_owned", "traceway.slo.instances",
    "traceway.proc.rss_mb",
}
POOLS = {"traceway.db.pool.open", "traceway.db.pool.in_use", "traceway.db.pool.idle", "traceway.db.pool.max_open"}


class Monitoring(unittest.TestCase):
    @unittest.skipUnless(SQLITE_TELEMETRY, "reads the SQLite telemetry database")
    def test_reporters_and_tasks(self):
        path = Path(self.enterContext(tempfile.TemporaryDirectory()))
        cfg = path / "bootstrap.yml"
        cfg.write_text("""organization: {name: Shop}
users: [{email: test@example.com, role: owner, password: test-1234}]
projects: [{name: Store, token: checkout-1234567}]
""")
        with serve(os.environ["SERVER"], path, secrets.token_hex(32), settings={
                "BOOTSTRAP_FILE": str(cfg), "OTEL_SERVICE_NAME": "self", "SYNTHETICS_POLL_SECONDS": "5",
                "MONITORING_TRACEWAY_URL": "checkout-1234567@http://127.0.0.1:{port}"}):
            time.sleep(13)
        with closing(sqlite3.connect(path / "traceway_telemetry.db")) as db:
            names = {n for (n,) in db.execute("SELECT DISTINCT name FROM metric_points WHERE json_extract(tags,'$.server_name')='self'")}
            self.assertEqual(GAUGES - names, set())
            pools = {(n, t) for n, t in db.execute(
                "SELECT name,json_extract(tags,'$.pool') FROM metric_points WHERE name LIKE 'traceway.db.pool.%'")}
            self.assertEqual({(n, p) for n in POOLS for p in ("main", "telemetry")} - pools, set())
            tasks = [t for (t,) in db.execute("SELECT task_name FROM tasks_v2 WHERE server_name='self'")]
            self.assertIn("retention.telemetry", tasks)
            for idle in ("outbox.drain", "oncall.escalate", "notifications.evaluate", "retention.auth_tokens"):
                self.assertNotIn(idle, tasks)


if __name__ == "__main__":
    unittest.main()
