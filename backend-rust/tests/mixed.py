"""Simultaneous native reports, OTLP, query traffic and signed outage/recovery delivery."""
from concurrent.futures import ThreadPoolExecutor
import gzip
import json
import math
import threading
import time
import unittest
from urllib.parse import urlencode

import monitors
import symbols
from server import AT, Client, PAGE, iso, logs, metrics


class Mixed(unittest.TestCase):
    def test_overlap(self):
        monitor = monitors.Monitors("test_incident")
        monitor.setUp()
        self.addCleanup(monitor.doCleanups)
        c = monitor.c
        c.conn.timeout = 30
        channel = monitor.api("notification-channels",dict(name="Sink",channelType="webhook",
                              config=dict(url=monitor.url,secret="fixture")),201)
        monitor.api("notification-rules",dict(name="outage",channelId=channel["id"],ruleType="check_down",config={}),201)
        check = monitor.api(monitor.path,{**monitor.check,"failureThreshold":1},201)
        path = f'{monitor.path}/{check["id"]}'
        c.call("POST","otel/v1/metrics",metrics(),token=c.ingest)
        c.call("POST","otel/v1/logs",logs(3),token=c.ingest)
        browser = c.call("POST","projects",dict(name="Web",framework="react"),scoped=True,status=201)

        def client(project):
            other = Client(c.conn.port)
            other.project, other.token = project, c.token
            other.conn.timeout = 30
            self.addCleanup(other.conn.close)
            return other

        web = symbols.Symbols("test_debug_id_and_rotation")
        web.c = client(browser["id"])
        web.token = web.rotate()
        web.upload("app.js")
        stack = dict(recordedAt=iso(AT), stackTrace=symbols.STACK, debugIds={"bundle.js":symbols.DEBUG})
        native = gzip.compress(json.dumps(dict(collectionFrames=[dict(stackTraces=[stack]*8)])).encode())
        kinds = ["native"]*8 + ["logs"]*16 + ["promql"]*2 + ["logql"]*2
        gate = threading.Barrier(len(kinds)+1, timeout=30)
        repetitions = 32
        template = json.dumps(logs(128)).encode()
        query = urlencode(dict(time=AT+2, query='sum(count_over_time({service_name="orders"}[1m]))'))
        loki = f"loki/{c.project}/loki/api/v1/query?"+query
        prom = f"prometheus/{c.project}/api/v1/query?"+urlencode(dict(time=AT+2,query="sum(temp)"))

        def worker(kind, slot, conn):
            elapsed = []
            gate.wait()
            for batch in range(repetitions):
                start = time.monotonic()
                if kind=="logs":
                    doc = template.replace(b"Order ",f"{slot}/{batch}/".encode())
                    conn.call("POST","otel/v1/logs",doc,token=c.ingest)
                elif kind=="native":
                    conn.call("POST","report",native,token=browser["token"],headers={"Content-Encoding":"gzip"})
                elif kind=="promql":
                    self.assertEqual(conn.call("GET",prom)["data"]["result"][0]["value"][1],"2")
                else:
                    value = conn.call("GET",loki)["data"]["result"][0]["value"][1]
                    self.assertGreaterEqual(float(value),3)
                elapsed.append((time.monotonic()-start)*1000)
            return elapsed

        with ThreadPoolExecutor(max_workers=len(kinds)) as pool:
            jobs = [pool.submit(worker,k,i,client(c.project)) for i,k in enumerate(kinds)]
            start = time.monotonic()
            gate.wait()
            delays = []
            for code,level in [(500,"critical"),(200,"info")]:
                monitor.target.code=code
                before=time.monotonic()
                monitor.api(path+"/run",{})
                monitor.message("check_down",level)
                delays.append(round(1000*(time.monotonic()-before)))
            samples = {}
            for kind, job in zip(kinds,jobs):
                samples.setdefault(kind,[]).extend(job.result())
            seconds = time.monotonic()-start
        self.assertEqual(c.query(**PAGE)["pagination"]["total"],3+128*16*repetitions)
        web.verify(8*8*repetitions)
        self.assertEqual(monitor.api(path)["check"]["currentStatus"],"up")
        final=float(c.call("GET",loki)["data"]["result"][0]["value"][1])
        self.assertEqual(final,3+3*16*repetitions)
        print(json.dumps(dict(seconds=round(seconds,2),notice_ms=delays,
              p95_ms={k:round(sorted(v)[math.ceil(.95*len(v))-1],1) for k,v in samples.items()})))


if __name__=="__main__":
    unittest.main()
