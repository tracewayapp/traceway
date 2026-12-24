"""Work another instance began or left behind: runs, incidents, pages and deliveries that Go and Rust share."""
from concurrent.futures import ThreadPoolExecutor
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
import threading
import time
import unittest

from cancellation import DatabaseCase
from server import PAGE, fresh, iso

POSTGRES = "POSTGRES_HOST" in os.getenv("TEST_DATABASES", "")
FAST = dict(SYNTHETICS_POLL_SECONDS="5", OUTBOX_POLL_SECONDS="5", ONCALL_POLL_SECONDS="5")


class Receiver(BaseHTTPRequestHandler):
    def answer(self):
        self.rfile.read(int(self.headers.get("content-length") or 0))
        self.server.hits.append(self.path)
        time.sleep(4 if self.path == "/slow" else 0)
        self.send_response(200)
        self.send_header("content-length", "0")
        self.end_headers()
    do_GET = do_POST = answer

    def log_message(self, *_):
        pass


class Handover(DatabaseCase):
    def setUp(self):
        receiver = ThreadingHTTPServer(("127.0.0.1", 0), Receiver)
        receiver.daemon_threads, receiver.hits = True, []
        threading.Thread(target=receiver.serve_forever, daemon=True).start()
        self.addCleanup(receiver.shutdown)
        self.url, self.hits = f"http://127.0.0.1:{receiver.server_port}", receiver.hits
        self.c = self.enterContext(fresh(**FAST))
        self.root = f"organizations/{self.c.register()['organizations'][0]['id']}/"

    def api(self, method, path, body=None, status=200):
        return self.c.call(method, path, body, scoped=True, status=status)

    def until(self, read, expected, timeout=20):
        end = time.monotonic() + timeout
        while (actual := read()) != expected and time.monotonic() < end:
            time.sleep(.05)
        self.assertEqual(actual, expected)

    def check(self, path="/ok", **fields):
        body = dict(name="Site", checkType="http", intervalSeconds=86400, timeoutSeconds=5, failureThreshold=1,
                    config=dict(url=self.url + path)) | fields
        return self.api("POST", "synthetics/checks", body, 201)["id"], body

    def idle(self, check):
        """A monitor that already ran and is not due."""
        self.until(lambda: self.sql(f"SELECT current_status FROM synthetic_checks WHERE id={check}"), ["up"])
        self.hits.clear()

    def escalation(self, target, name="Duty"):
        step = dict(delayMinutes=5, targets=[target])
        policy = self.api("POST", self.root + "escalation-policies", dict(name=name, definition=dict(steps=[step])), 201)
        return self.api("POST", "notification-channels",
                        dict(name=name, channelType="escalation", config=dict(policyId=policy["id"])), 201)["id"]

    def pager(self, name="Pager"):
        hook = self.api("POST", "notification-channels",
                        dict(name=name, channelType="webhook", config=dict(url=self.url + "/page")), 201)
        return self.escalation(dict(type="channel", id=hook["id"]))

    def test_an_edited_monitor_runs_at_once(self):
        check, body = self.check()
        self.idle(check)
        self.api("PUT", f"synthetics/checks/{check}", body | dict(intervalSeconds=30))
        self.until(lambda: self.hits.count("/ok"), 1)

    def test_a_run_lost_with_its_executor_does_not_stop_the_monitor(self):
        check, _ = self.check()
        self.idle(check)
        now = time.time()
        self.sql(f"""INSERT INTO check_runs(check_id,project_id,check_type,status,scheduled_for,expires_at,claimed_at,claimed_by,created_at)
            VALUES({check},'{self.c.project}','http','claimed','{iso(now)}','{iso(now + 30)}','{iso(now)}','backend:gone','{iso(now)}');
            UPDATE synthetic_checks SET next_run_at='{iso(now)}' WHERE id={check};""")
        self.api("POST", f"synthetics/checks/{check}/run", {}, 422)
        self.until(lambda: self.hits.count("/ok"), 1)

    def test_an_open_incident_is_not_opened_again(self):
        check, body = self.check()
        self.idle(check)
        self.sql(f"""INSERT INTO check_incidents(check_id,project_id,started_at,error_message)
            VALUES({check},'{self.c.project}','{iso(time.time())}','earlier');""")
        self.api("PUT", f"synthetics/checks/{check}", body | dict(config=dict(url="http://127.0.0.1:1/")))
        self.sql(f"UPDATE synthetic_checks SET next_run_at='{iso(time.time())}' WHERE id={check};")
        self.until(lambda: self.sql(f"SELECT current_status FROM synthetic_checks WHERE id={check}"), ["down"])
        self.assertEqual(self.sql("SELECT error_message FROM check_incidents WHERE resolved_at IS NULL"), ["earlier"])

    def test_a_missed_run_names_the_scheduler(self):
        check, _ = self.check()
        self.idle(check)
        old = iso(time.time() - 60)
        self.sql(f"""INSERT INTO check_runs(check_id,project_id,check_type,scheduled_for,expires_at,created_at)
            VALUES({check},'{self.c.project}','http','{old}','{old}','{old}');""")
        body = dict(status="missed", fromDate=iso(time.time() - 3600), toDate=iso(time.time() + 3600), **PAGE)
        read = lambda: [(r["executedBy"], r["tlsDaysRemaining"]) for r in
                        self.api("POST", f"synthetics/checks/{check}/results", body)["data"]]
        self.until(read, [("scheduler", -1)])

    @unittest.skipUnless(POSTGRES, "row locks")
    def test_pausing_while_a_run_finishes(self):
        self.sql("""CREATE FUNCTION linger() RETURNS TRIGGER LANGUAGE plpgsql AS $$
                BEGIN IF OLD.claimed_by<>'' THEN PERFORM pg_sleep(1.5); END IF; RETURN NULL; END $$;
            CREATE TRIGGER linger AFTER DELETE ON check_runs FOR EACH ROW EXECUTE FUNCTION linger();""")
        check, _ = self.check()
        self.until(lambda: self.sql("SELECT count(*) FROM pg_stat_activity WHERE wait_event='PgSleep'"), ["1"])
        # What a pause on another instance does: the monitor first, then its runs.
        self.sql(f"""BEGIN; SELECT id FROM synthetic_checks WHERE id={check} FOR UPDATE;
            UPDATE check_runs SET expires_at=created_at WHERE check_id={check}; COMMIT;""")
        self.until(lambda: self.sql("SELECT count(*) FROM check_runs"), ["0"], 3)
        self.assertEqual(self.sql(f"SELECT current_status FROM synthetic_checks WHERE id={check}"), ["up"])

    @unittest.skipUnless(POSTGRES, "row locks")
    def test_deleting_a_monitor_locks_it_before_its_pages(self):
        check, _ = self.check(config=dict(url="http://127.0.0.1:1/"))
        self.api("POST", "notification-rules", dict(name="Down", channelId=self.pager(), ruleType="check_down", config={}), 201)
        self.until(lambda: self.sql("SELECT status FROM pages"), ["open"])
        self.sql(f"""UPDATE synthetic_checks SET enabled=false;
            CREATE FUNCTION linger() RETURNS TRIGGER LANGUAGE plpgsql AS $$ BEGIN PERFORM pg_sleep(2); RETURN NULL; END $$;
            CREATE TRIGGER linger AFTER UPDATE ON pages FOR EACH ROW WHEN (NEW.status='resolved') EXECUTE FUNCTION linger();""")
        # What a probe finishing on another instance does: the monitor first, then its page.
        with ThreadPoolExecutor(1) as other:
            probe = other.submit(self.sql, f"""SELECT pg_sleep(1); BEGIN;
                SELECT id FROM synthetic_checks WHERE id={check} FOR NO KEY UPDATE; UPDATE pages SET updated_at=updated_at; COMMIT;""")
            self.api("DELETE", f"synthetics/checks/{check}")
            probe.result()
        self.assertEqual(self.sql("SELECT status FROM pages"), ["resolved"])

    @unittest.skipUnless(POSTGRES, "PostgreSQL only")
    def test_a_frozen_peer_does_not_stop_the_dashboard(self):
        frozen = threading.Thread(target=lambda: self.sql(
            "BEGIN; SELECT pg_advisory_xact_lock(824737004); SELECT pg_sleep(20); COMMIT;"), daemon=True)
        frozen.start()
        self.until(lambda: self.sql("SELECT count(*) FROM pg_stat_activity WHERE wait_event='PgSleep'"), ["1"])
        slowest = 0
        for _ in range(12):
            start = time.monotonic()
            self.api("GET", "slos")
            slowest = max(slowest, time.monotonic() - start)
            time.sleep(1)
        self.assertLess(slowest, 5)
        self.assertTrue(frozen.is_alive())
        frozen.join()

    def test_pages_pass_slow_receivers(self):
        pager, now = self.pager(), iso(time.time() - 60)
        config, message = json.dumps(dict(url=self.url + "/slow")), json.dumps(dict(Subject="s", Body="b"))
        for _ in range(4):
            self.sql(f"""INSERT INTO notification_outbox(kind,adapter_type,adapter_config,message,next_attempt_at,created_at)
                VALUES('rule','webhook','{config}','{message}','{now}','{now}');""")
        self.api("POST", f"notification-channels/{pager}/test", {})
        self.until(lambda: self.hits.count("/page"), 1, 3)
        self.until(lambda: self.hits.count("/slow"), 4, 3)

    def test_a_page_reaches_a_channel_with_a_long_name(self):
        self.api("POST", f"notification-channels/{self.pager('N' * 196)}/test", {})
        self.until(lambda: self.hits.count("/page"), 1)
        # Not a fire of the rule: a restarted instance would count it into the rule's cooldown.
        self.assertEqual(self.sql("SELECT count(*) FROM notification_outbox WHERE rule_id IS NULL AND kind='page'"), ["1"])

    def test_chain(self):
        def method(kind, **config):
            return self.api("POST", "contact-methods", dict(methodType=kind, config=config), 201)["id"]
        slack, mail = method("slack", webhookUrl="https://hooks.slack.com/services/a/b/c"), method("email", email="duty@example.com")
        steps = [dict(contactMethodId=slack, delayMinutes=1), dict(contactMethodId=mail, delayMinutes=10)]
        self.api("PUT", "user-notification-rules", dict(high=[], low=steps))
        self.sql("UPDATE notification_outbox SET status='cancelled';")
        self.api("POST", f"notification-channels/{self.escalation(dict(type='user', id=1))}/test", {})
        log = lambda: self.sql("SELECT target_desc FROM page_notifications ORDER BY id")
        self.until(log, ["Owner (slack), +1m", "d***@example.com (email), +10m"])
        self.api("PUT", f"contact-methods/{mail}", dict(enabled=False))
        self.assertEqual(self.api("PUT", "user-notification-rules", dict(high=[], low=steps), 422)["error"],
                         "A step references a disabled contact method. Enable it first.")

    def test_renaming_a_rule_keeps_its_page(self):
        channel = self.api("POST", "notification-channels", dict(name="Hook", channelType="webhook", config=dict(url=self.url)), 201)["id"]
        body = dict(name="Depth", channelId=channel, ruleType="metric_threshold", cooldownMinutes=5, enabled=False,
                    config=dict(metricName="q", aggregation="avg", operator="gt", threshold=1, lookbackMinutes=5))
        rule = self.api("POST", "notification-rules", body, 201)["id"]
        self.sql(f"""UPDATE notification_rules SET config='{json.dumps(dict(body["config"], threshold=1.0))}' WHERE id={rule};
            INSERT INTO notification_rule_states(rule_id,firing,updated_at,detail) VALUES({rule},true,'{iso(time.time())}','');""")
        self.api("PUT", f"notification-rules/{rule}", dict(body, name="Renamed"))
        self.assertEqual(self.sql("SELECT count(*) FROM notification_rule_states"), ["1"])
        self.api("PUT", f"notification-rules/{rule}", dict(body, config=dict(body["config"], threshold=2)))
        self.assertEqual(self.sql("SELECT count(*) FROM notification_rule_states"), ["0"])

    def test_renaming_an_slo_keeps_its_history(self):
        for stored in ("250", "250.0"):
            body = dict(name="Fast " + stored, sliKind="endpoint", sliConfig=dict(good="latency", latencyThresholdMs=250),
                        targetPercent=99, windowDays=7, enabled=False)
            slo = self.api("POST", "slos", body, 201)["id"]
            config = '{"endpoint":"","good":"latency","latencyThresholdMs":%s}' % stored
            self.sql(f"UPDATE slos SET sli_config='{config}',status='healthy',current_sli=98.5 WHERE id={slo}")
            self.api("PUT", f"slos/{slo}", dict(body, name="Renamed " + stored))
            self.assertEqual(self.sql(f"SELECT status FROM slos WHERE id={slo}"), ["healthy"])
            self.api("PUT", f"slos/{slo}", dict(body, sliConfig=dict(good="latency", latencyThresholdMs=300)))
            self.assertEqual(self.sql(f"SELECT status FROM slos WHERE id={slo}"), ["no_data"])

    def test_a_deleted_slo_takes_its_deliveries_along(self):
        slo = self.api("POST", "slos", dict(name="API", windowDays=7, sliKind="endpoint", targetPercent=95,
                       sliConfig=dict(good="availability")), 201)["id"]
        channel = self.pager()
        rule = self.api("POST", "notification-rules", dict(name="Burn", channelId=channel, ruleType="slo_budget_consumed",
                        config=dict(sloId=slo, consumedPercent=50)), 201)["id"]
        far, now = "2099-01-01", iso(time.time())
        self.sql(f"""INSERT INTO pages(id,organization_id,project_id,rule_id,rule_type,dedup_key,last_event_at,created_at,updated_at)
                SELECT 42,organization_id,id,{rule},'slo_budget_consumed','{rule}|slo:{slo}','{now}','{now}','{now}' FROM projects;
            INSERT INTO page_notifications(id,page_id,created_at) VALUES(7,42,'{now}');
            INSERT INTO notification_outbox(kind,status,adapter_type,cancel_key,page_notification_id,next_attempt_at,created_at,claimed_at)
                VALUES('page','sending','email','page:42',7,'{far}','{now}','{now}');""")
        self.api("DELETE", f"slos/{slo}")
        self.assertEqual(self.sql("SELECT status FROM pages"), ["resolved"])
        self.assertEqual(self.sql("SELECT status FROM notification_outbox"), ["cancelled"])
        self.assertEqual(self.sql("SELECT status FROM page_notifications"), ["cancelled"])

if __name__ == "__main__":
    unittest.main()
