"""Trigger rule evaluation through real ingestion and inspect a signed local webhook."""
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
import contextlib
from http.client import HTTPConnection
from http.server import HTTPServer
import json
import queue
import threading
import time
import unittest
from uuid import uuid4

from ai import payload
from monitors import Endpoint
from server import fresh, iso


class Alerts(unittest.TestCase):
    def setUp(self):
        target = self.enterContext(HTTPServer(('127.0.0.1',0),Endpoint))
        target.code = 200
        self.messages = target.messages = queue.Queue()
        threading.Thread(target=target.serve_forever,args=(.01,),daemon=True).start()
        self.addCleanup(target.shutdown)
        self.c = self.enterContext(fresh(NOTIFICATION_POLL_SECONDS='5'))
        self.c.register()
        cfg = dict(url=f'http://127.0.0.1:{target.server_port}/',secret='fixture')
        self.channel = self.c.call('POST','notification-channels',dict(name='Sink',channelType='webhook',config=cfg),scoped=True,status=201)

    def rules(self,rules):
        for kind,cfg in rules.items():
            body = dict(name=kind,ruleType=kind,config=cfg,channelId=self.channel['id'])
            self.c.call('POST','notification-rules',body,scoped=True,status=201)

    def expect(self,rules):
        received = {}
        deadline = time.time()+12
        while set(received)!=set(rules):
            try:
                msg, signed = self.messages.get(timeout=max(0,deadline-time.time()))
            except queue.Empty:
                self.fail(f'missing {set(rules)-set(received)} received {received}')
            self.assertTrue(signed)
            received[msg['ruleType']] = msg['subject']
        return received

    def test_ai(self):
        self.c.call('PUT','projects',dict(name='Orders',framework='opentelemetry',aiFlaggedLanguages=[],
                                           aiFlaggedTerms=['review code']),scoped=True)
        rules = dict(ai_trace_cost=dict(thresholdCost=0.4),ai_conversation_cost=dict(thresholdCost=0.75),
                     ai_flagged_content=dict(terms=['review code']))
        self.rules(rules)
        self.c.call('POST','otel/v1/traces',payload(),token=self.c.ingest)
        self.assertIn('review code',self.expect(rules)['ai_flagged_content'])

    def test_slo_recovery(self):
        from native import frame
        self.c.call("POST", "report", frame(), token=self.c.ingest)
        data = dict(name="API", windowDays=7, sliKind="endpoint",
                    sliConfig=dict(good="availability"), targetPercent=95)
        self.c.call("POST", "slos", data, scoped=True, status=201)
        rules = dict(slo_burn_rate=dict(sloId=1, longWindowMinutes=60, shortWindowMinutes=30,
                                       burnRateThreshold=4),
                     slo_budget_consumed=dict(sloId=1, consumedPercent=80))
        self.rules(rules)
        self.assertEqual(self.expect(rules), {
            "slo_burn_rate": '[Orders] SLO "API" burn rate 10.0x',
            "slo_budget_consumed": '[Orders] SLO "API" error budget exhausted'})
        self.c.call("PUT", "slos/1", dict(data, enabled=False), scoped=True)
        rules_copy = rules.copy()
        for _ in rules:
            msg, signed = self.messages.get(timeout=12)
            self.assertTrue(signed)
            self.assertEqual(msg["subject"], '[Orders] SLO "API" recovered')
            self.assertEqual(msg["body"], 'The SLO "API" recovered. The SLO was disabled.')
            self.assertEqual(msg["severity"], "info")
            del rules_copy[msg["ruleType"]]

    def test_silence(self):
        from contextlib import closing
        import sqlite3
        self.rules(dict(metric_threshold=dict(metricName="cpu", groupBy=["zone"], aggregation="avg",
                                               operator="gt", thresholdValue=3)))
        db = self.enterContext(closing(sqlite3.connect(self.c.directory/"traceway.db")))
        t = time.time()
        with db:
            for name, age in [("gone", 3700), ("slow", 3300), ("resumed", 3700), ("missing", None)]:
                label = f"cpu{{zone={name}}}"
                db.execute("""INSERT INTO notification_rule_firing(rule_id, token, page_key, since, silent_since)
                              VALUES(1, ?, ?, ?, ?)""",
                           (label, "1|"+label, iso(t-7200), iso(t-age) if age else None))
        # An empty metric cannot confirm that any individual zone went away.
        with self.assertRaises(queue.Empty):
            self.messages.get(timeout=6)
        point = dict(name="cpu", value=5, tags=dict(zone="resumed"), recordedAt=iso(time.time()-1))
        self.c.call("POST", "report", dict(collectionFrames=[dict(metrics=[point])]), token=self.c.ingest)
        messages = {}
        for _ in range(2):
            msg, signed = self.messages.get(timeout=12)
            self.assertTrue(signed)
            messages[msg["subject"]] = msg
        self.assertIn("[Orders] Metric cpu{zone=resumed} is 5.00 (threshold: gt 3.00)", messages)
        self.assertEqual(messages["[Orders] Metric cpu{zone=gone} stopped reporting, alert closed"]["severity"], "info")
        state = dict(db.execute("SELECT token, silent_since FROM notification_rule_firing"))
        self.assertNotIn("cpu{zone=gone}", state)
        self.assertIsNone(state["cpu{zone=resumed}"])
        self.assertTrue(state["cpu{zone=slow}"])
        self.assertTrue(state["cpu{zone=missing}"])

    def test_overflow(self):
        from contextlib import closing
        import sqlite3
        self.rules(dict(metric_threshold=dict(metricName="cpu", groupBy=["zone"], aggregation="avg",
                                               operator="gt", thresholdValue=3)))

        def submit(values):
            points = [dict(name="cpu", value=v, tags=dict(zone=str(i)), recordedAt=iso(time.time()-1))
                      for i, v in enumerate(values)]
            self.c.call("POST", "report", dict(collectionFrames=[dict(metrics=points)]), token=self.c.ingest)

        db = self.enterContext(closing(sqlite3.connect(self.c.directory/"traceway.db")))
        def wait_for(count):
            deadline = time.monotonic() + 16
            while time.monotonic() < deadline:
                if db.execute("SELECT COUNT(*) FROM notification_outbox").fetchone()[0] == count:
                    return {row[0] for row in db.execute("SELECT token FROM notification_rule_firing")}
                time.sleep(.1)
            self.fail(f"expected {count} notices")

        submit(range(4, 56))
        self.assertEqual(wait_for(51), {"cpu:overflow"} | {f"cpu{{zone={i}}}" for i in range(2, 52)})
        submit([-60]*52)
        self.assertEqual(wait_for(102), set())
        subjects = [message[0] for message in db.execute("SELECT json_extract(message,'$.Subject') FROM notification_outbox")]
        self.assertIn("[Orders] Metric cpu: 2 more series breach the threshold (gt 3.00)", subjects)
        self.assertIn("[Orders] Metric cpu recovered: no series breaches the threshold (gt 3.00)", subjects)

    def test_poll(self):
        rules = dict(error_rate_threshold=dict(thresholdPercent=50,minRequests=1),
                     endpoint_p95_threshold=dict(endpoint='GET /',thresholdMs=100),
                     endpoint_p99_threshold=dict(endpoint='GET /',thresholdMs=100),
                     apdex_drop=dict(thresholdApdex=0.95,minRequests=1),
                     error_count_threshold=dict(thresholdCount=1),
                     endpoint_error_rate=dict(endpoint='GET /',thresholdPercent=50,minRequests=1),
                     task_duration_threshold=dict(taskName='send',thresholdMs=100),
                     metric_threshold=dict(metricName='cpu',aggregation='avg',thresholdValue=3,operator='gt'))
        self.rules(rules)
        at=iso(time.time()-1)
        traces=[dict(id=str(uuid4()),endpoint=name,duration=200000000,statusCode=500,
                     recordedAt=at,isTask=task) for name,task in [('GET /',False),('send',True)]]
        frame=dict(traces=traces,metrics=[dict(name='cpu',value=5,recordedAt=at)],
                   stackTraces=[dict(stackTrace='OrderError: failure',recordedAt=at)])
        self.c.call('POST','report',dict(collectionFrames=[frame]),token=self.c.ingest)
        messages=self.expect(rules)
        self.assertIn('200ms',messages['endpoint_p95_threshold'])
        self.assertIn('100.0%',messages['error_rate_threshold'])

    def test_endless_window(self):
        """A lookbackMinutes past what a time can hold looks at everything there is."""
        body = dict(name='past', ruleType='error_count_threshold', channelId=self.channel['id'],
                    config=dict(thresholdCount=1, lookbackMinutes=162129586585336416))
        self.c.call('POST', 'notification-rules', body, scoped=True, status=201)
        frame = dict(stackTraces=[dict(stackTrace='OrderError: failure', recordedAt=iso(time.time()-3600))])
        self.c.call('POST', 'report', dict(collectionFrames=[frame]), token=self.c.ingest)
        received = []
        deadline = time.time()+13
        while time.time() < deadline:
            try:
                received.append(self.messages.get(timeout=max(0, deadline-time.time()))[0])
            except queue.Empty:
                break
        self.assertEqual([m.get('ruleName') for m in received], ['past'], received)
        self.assertEqual(received[0]['subject'], '[Orders] 1 errors in last 162129586585336416 minutes')

    def test_a_new_error_that_many_send_at_once(self):
        """Whoever stores it last still finds it new, and they alert once together."""
        self.rules(dict(new_error={}))
        def send(barrier,name):
            trace = dict(stackTrace=f'{name}Error: boom\n  at {name}.go:1',recordedAt=iso(time.time()),attributes={})
            with closing(HTTPConnection('127.0.0.1',self.c.conn.port,timeout=30)) as conn:
                barrier.wait()
                conn.request('POST','/api/report',json.dumps(dict(collectionFrames=[dict(stackTraces=[trace])])),
                             {'Content-Type':'application/json','Authorization':'Bearer '+self.c.ingest})
                self.assertEqual(conn.getresponse().status,200)
        names = [first+second for first in ('Alpha','Bravo','Delta','Echo') for second in ('Kilo','Lima','Oscar','Tango','Zulu')]
        with ThreadPoolExecutor(8) as pool:
            for name in names:
                barrier = threading.Barrier(8)
                list(pool.map(lambda _: send(barrier,name),range(8)))
        found = []
        with contextlib.suppress(queue.Empty):
            while True:
                message,_ = self.messages.get(timeout=5 if len(found)<len(names) else 1)
                found.append(message['subject']+message.get('body',''))
        self.assertEqual({name: sum(name+'Error' in text for text in found) for name in names},dict.fromkeys(names,1))


if __name__ == '__main__':
    unittest.main()
