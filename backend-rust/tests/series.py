"""A grouped alert retains its individual series across a server restart."""
from http.server import HTTPServer
import os
from pathlib import Path
import queue
import secrets
import tempfile
import threading
import time
import unittest

from monitors import Endpoint
from server import iso, serve


class Grouped(unittest.TestCase):
    def test_edit(self):
        from server import fresh
        c = self.enterContext(fresh(NOTIFICATION_POLL_SECONDS="5"))
        org = c.register()["organizations"][0]["id"]
        policy = dict(name="Primary", definition=dict(steps=[
            dict(delayMinutes=2, targets=[dict(type="user", id=1)])]))
        c.call("POST", f"organizations/{org}/escalation-policies", policy, status=201)
        channel = c.call("POST", "notification-channels", dict(name="Duty", channelType="escalation",
                         config=dict(policyId=1)), scoped=True, status=201)
        rule = dict(name="CPU", channelId=channel["id"], ruleType="metric_threshold",
                    config=dict(metricName="cpu", groupBy=["zone"], aggregation="avg", operator="gt", thresholdValue=3))
        for name in ("change", "disable", "delete"):
            c.call("POST", "notification-rules", dict(rule, name=name), scoped=True, status=201)
        point = dict(name="cpu", value=7, tags=dict(zone="long" * 100), recordedAt=iso(time.time()-1))
        c.call("POST", "report", dict(collectionFrames=[dict(metrics=[point])]), token=c.ingest)

        def opened():
            return c.call("GET", "pages/open-count", scoped=True)["count"]

        deadline = time.time() + 14
        while opened() != 3 and time.time() < deadline:
            time.sleep(.1)
        self.assertEqual(opened(), 3)
        c.call("PUT", "notification-rules/1", rule, scoped=True)
        self.assertEqual(opened(), 3)
        rule["config"]["thresholdValue"] = 10
        c.call("PUT", "notification-rules/1", rule, scoped=True)
        self.assertEqual(opened(), 2)
        c.call("POST", "notification-rules/2/toggle", dict(enabled=False), scoped=True)
        self.assertEqual(opened(), 1)
        c.call("DELETE", "notification-rules/3", scoped=True)
        self.assertEqual(opened(), 0)

    def test_restart(self):
        target = self.enterContext(HTTPServer(("127.0.0.1", 0), Endpoint))
        target.code = 200
        target.messages = queue.Queue()
        threading.Thread(target=target.serve_forever, args=(.01,), daemon=True).start()
        self.addCleanup(target.shutdown)
        directory = Path(self.enterContext(tempfile.TemporaryDirectory()))
        key = secrets.token_hex(32)

        def start(server):
            return serve(server, directory, key, settings=dict(NOTIFICATION_POLL_SECONDS="5"))

        def submit(c, **observations):
            at = iso(time.time() - 1)
            points = [dict(name="cpu", value=v, tags=dict(zone=k), recordedAt=at)
                      for k, v in observations.items()]
            c.call("POST", "report", dict(collectionFrames=[dict(metrics=points)]), token=token)

        def notices():
            out = {}
            for _ in range(2):
                msg, signed = target.messages.get(timeout=14)
                self.assertTrue(signed)
                out[msg["subject"]] = msg
            return out

        with start(os.environ["SERVER"]) as c:
            c.register()
            token = c.ingest
            channel = c.call("POST", "notification-channels", dict(name="Test", channelType="webhook",
                config=dict(url=f"http://127.0.0.1:{target.server_port}/", secret="fixture")),
                scoped=True, status=201)
            config = dict(metricName="cpu", groupBy=["zone"], aggregation="avg", operator="gt", thresholdValue=3)
            c.call("POST", "notification-rules", dict(name="CPU", ruleType="metric_threshold",
                   config=config, channelId=channel["id"], cooldownMinutes=60), scoped=True, status=201)
            submit(c, a=4, b=7, c1=0)
            self.assertEqual(set(notices()), {"[Orders] Metric cpu{zone=a} is 4.00 (threshold: gt 3.00)",
                                               "[Orders] Metric cpu{zone=b} is 7.00 (threshold: gt 3.00)"})
            # Wait for the worker to commit delivery before shutting the server down.
            if not os.environ.get("TEST_DATABASES"):
                import sqlite3
                from contextlib import closing
                with closing(sqlite3.connect(directory / "traceway.db")) as db:
                    for _ in range(100):
                        if db.execute("SELECT COUNT(*) FROM notification_outbox WHERE status='sent'").fetchone()[0] == 2:
                            break
                        time.sleep(.02)
                    else:
                        self.fail("webhook delivery never committed")
        with start(os.getenv("RESTART", os.environ["SERVER"])) as c:
            submit(c, a=0, b=7, c1=10)
            messages = notices()
            self.assertIn("[Orders] Metric cpu{zone=a} recovered: 2.00 (threshold: gt 3.00)", list(messages))
            recovered = messages["[Orders] Metric cpu{zone=a} recovered: 2.00 (threshold: gt 3.00)"]
            self.assertEqual(recovered["severity"], "info")
            self.assertIn("no longer violates", recovered["body"])
            self.assertIn("[Orders] Metric cpu{zone=c1} is 5.00 (threshold: gt 3.00)", messages)
            with self.assertRaises(queue.Empty):
                target.messages.get(timeout=.5)


if __name__ == "__main__":
    unittest.main()
