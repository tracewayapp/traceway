"""Abruptly lose a replica with a write in progress and SLO leases outstanding."""

import json
import os
import secrets
import signal
import subprocess
import tempfile
import time
import unittest
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
from http.client import RemoteDisconnected
from pathlib import Path

from native import frame
from server import WINDOW, serve


class Crash(unittest.TestCase):
    def setUp(self):
        env = json.loads(os.environ["TEST_DATABASES"])
        self.psql = [
            "psql",
            "-XqAt",
            "-v",
            "ON_ERROR_STOP=1",
            "-h",
            env["POSTGRES_HOST"],
            "-p",
            env["POSTGRES_PORT"],
            "-U",
            env["POSTGRES_USERNAME"],
            "-d",
            env["POSTGRES_DATABASE"],
        ]
        self.env = dict(os.environ, PGPASSWORD=env["POSTGRES_PASSWORD"])
        self.key = secrets.token_hex(32)

    def sql(self, statement):
        return subprocess.check_output(
            self.psql, input=statement, env=self.env, text=True, timeout=10
        ).strip()

    def wait(self, read, expected, timeout=25):
        end = time.monotonic() + timeout
        while True:
            result = read()
            if result == expected:
                return
            if time.monotonic() >= end:
                self.assertEqual(result, expected)
            time.sleep(0.25 if timeout < 60 else 2)

    def leases(self):
        return self.sql("""SELECT owner || ':' || count(*) FROM slo_shard_leases
            WHERE expires_at>now() GROUP BY owner ORDER BY owner""").splitlines()

    @contextmanager
    def replica(self, binary):
        with (
            tempfile.TemporaryDirectory() as d,
            serve(binary, Path(d), self.key, settings={"SLO_POLL_SECONDS": "5"}) as c,
        ):
            yield c

    def interrupt_insert(self, victim):
        # The trigger runs after PostgreSQL inserts the row but before the
        # handler can receive its result and commit. No timing guess is needed.
        self.sql("""
            CREATE FUNCTION hold_filter() RETURNS TRIGGER LANGUAGE plpgsql AS $$
            BEGIN PERFORM pg_advisory_xact_lock(2398137); RETURN NEW; END $$;
            CREATE TRIGGER hold_filter AFTER INSERT ON saved_filters
                FOR EACH ROW EXECUTE FUNCTION hold_filter();
        """)
        data = {"name": "Crash", "page": "logs", "query": "search=incident"}
        with ThreadPoolExecutor(1) as pool:
            with subprocess.Popen(
                self.psql, env=self.env, text=True, stdin=subprocess.PIPE, stdout=subprocess.PIPE
            ) as lock:
                lock.stdin.write("SELECT pg_advisory_lock(2398137);\n")
                lock.stdin.flush()
                self.assertEqual(lock.stdout.readline(), "\n")
                pending = pool.submit(
                    victim.call, "POST", "saved-filters", data, scoped=True, status=201
                )
                self.wait(
                    lambda: self.sql("""SELECT count(*) FROM pg_locks WHERE locktype='advisory'
                    AND objid=2398137 AND NOT granted"""),
                    "1",
                    8,
                )
                self.assertFalse(pending.done())
                victim.process.kill()
                self.assertEqual(victim.process.wait(timeout=5), -signal.SIGKILL)
                lock.stdin.close()
                self.assertEqual(lock.wait(timeout=5), 0)
            with self.assertRaises((RemoteDisconnected, ConnectionResetError)):
                pending.result(timeout=5)
        self.wait(
            lambda: self.sql(
                "SELECT count(*) FROM pg_locks WHERE locktype='advisory' AND objid=2398137"
            ),
            "0",
        )
        self.sql("DROP TRIGGER hold_filter ON saved_filters; DROP FUNCTION hold_filter();")
        self.assertEqual(self.sql("SELECT count(*) FROM saved_filters"), "0")
        return data

    def test_takeover(self):
        binary = os.environ["SERVER"]
        peer = os.getenv("SHARD_PEER", binary)
        with self.replica(binary) as live:
            live.register()
            self.wait(lambda: self.sql("SELECT count(*) FROM slo_shard_leases"), "64")
            owner = self.sql("SELECT owner FROM slo_workers")
            with self.replica(peer) as victim:
                victim.token, victim.project = live.token, live.project
                self.wait(lambda: self.sql("SELECT count(*) FROM slo_workers"), "2")
                dead = self.sql(f"SELECT owner FROM slo_workers WHERE owner<>'{owner}'")
                self.assertTrue(dead)
                split = sorted([owner + ":32", dead + ":32"])
                self.wait(self.leases, split)
                # Select a real shard owned by the victim even when Go distributes them randomly.
                shard = int(self.sql(f"SELECT min(shard) FROM slo_shard_leases WHERE owner='{dead}'"))
                self.sql(f"SELECT setval(pg_get_serial_sequence('slos','id'),{shard + 64},false)")
                victim.call("POST", "report", frame(), token=live.ingest)
                data = self.interrupt_insert(victim)
                self.assertEqual(self.leases(), split)
                self.assertEqual(self.sql("SELECT count(*) FROM slo_workers"), "2")
                live.call("POST", "saved-filters", data, scoped=True, status=201)
                obj = live.call(
                    "POST",
                    "slos",
                    {
                        "name": "Availability",
                        "sliKind": "endpoint",
                        "sliConfig": {"good": "availability"},
                        "windowDays": 7,
                        "targetPercent": 95,
                    },
                    scoped=True,
                    status=201,
                )
                self.assertEqual(obj["id"] % 64, shard)
                path = "slos/" + str(obj["id"])

                def snapshot():
                    return live.call("GET", path, scoped=True)["slo"]

                before = self.sql(f"SELECT seen_at FROM slo_workers WHERE owner='{owner}'")
                self.wait(
                    lambda: self.sql(
                        f"SELECT seen_at>'{before}' FROM slo_workers WHERE owner='{owner}'"
                    ),
                    "t",
                )
                self.assertEqual(self.leases(), split)
                self.assertIsNone(snapshot()["currentSli"])
                # Only the killed owner's timestamps advance in fast mode. The
                # surviving worker must still discover, claim and compute the shard.
                real = os.getenv("TEST_REAL_LEASE") == "1"
                if not real:
                    self.sql(f"""BEGIN;
                        UPDATE slo_workers SET seen_at=now()-interval '6 minutes' WHERE owner='{dead}';
                        UPDATE slo_shard_leases SET expires_at=now()-interval '1 second' WHERE owner='{dead}';
                        COMMIT;""")
                self.wait(self.leases, [owner + ":64"], 330 if real else 25)
                self.wait(lambda: snapshot()["currentSli"], 50)
                self.assertEqual(snapshot()["status"], "breached")
                (bucket,) = live.call(
                    "POST", path + "/series", dict(WINDOW, intervalMinutes=1), scoped=True
                )["buckets"]
                self.assertEqual((bucket["good"], bucket["total"]), (1, 2))
                self.sql(
                    f"UPDATE slo_workers SET seen_at=now()-interval '11 minutes' WHERE owner='{dead}'"
                )
                self.wait(lambda: self.sql("SELECT count(*) FROM slo_workers"), "1")
            with self.replica(peer) as joined:
                joined.token, joined.project = live.token, live.project
                self.wait(lambda: self.sql("SELECT count(*) FROM slo_workers"), "2")
                new = self.sql(f"SELECT owner FROM slo_workers WHERE owner<>'{owner}'")
                self.assertNotEqual(dead, new)
                self.wait(self.leases, sorted([owner + ":32", new + ":32"]))
                (row,) = joined.call("GET", "saved-filters?page=logs", scoped=True)["data"]
                self.assertEqual(row["name"], "Crash")
                self.assertEqual(joined.call("GET", path, scoped=True)["slo"]["currentSli"], 50)
            self.wait(self.leases, [owner + ":64"])
        self.assertEqual(self.sql("SELECT count(*) FROM slo_shard_leases"), "0")
        self.assertEqual(self.sql("SELECT count(*) FROM slo_workers"), "0")


if __name__ == "__main__":
    unittest.main()
