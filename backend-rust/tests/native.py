"""Private regression fixtures for legacy clients."""
from contextlib import closing
import gzip
import hashlib
import json
import sqlite3
import statistics
import sys
import time
import unittest
from uuid import UUID

from server import AT, PAGE, WINDOW, fresh, iso

ROOT, CHILD, LEAF, SESSION = [str(UUID(int=n)) for n in (33, 34, 35, 36)]
HEX = UUID(ROOT).hex


def frame():
    return dict(serverName="api", appVersion="v2", collectionFrames=[dict(
        traces=[dict(id=ROOT, endpoint="GET /orders", recordedAt=iso(AT), duration=50000000,
                     statusCode=500, bodySize=312, clientIP="192.0.2.1",
                     attributes={"customer":"north"}, spans=[
                         dict(id=CHILD, name="db", startTime=iso(AT), duration=20000000),
                         dict(id=LEAF, parentSpanId=CHILD, name="find", startTime=iso(AT),
                              duration=10000000), None]),
                dict(endpoint="cleanup", isTask=True, duration=10000000, recordedAt=iso(AT)),
                dict(endpoint="GET /missing", statusCode=404, recordedAt=iso(AT)), None],
        stackTraces=[dict(stackTrace="Error: failed", recordedAt=iso(AT), traceId=ROOT,
                          sessionId=SESSION, attributes={"user":"test"})],
        metrics=[dict(name="orders", value=42, recordedAt=iso(AT), tags={"server_name":"wrong"})],
        sessions=[dict(id=SESSION, startedAt=iso(AT), endedAt=iso(AT+15), clientIP="192.0.2.42")])])


class Native(unittest.TestCase):
    def setUp(self):
        self.c = self.enterContext(fresh())
        self.c.register()

    def post(self, path, **extra):
        return self.c.call("POST", path, {**PAGE,**WINDOW,**extra}, scoped=True)

    def send(self, data, status=200):
        return self.c.call("POST", "report", data, token=self.c.ingest, status=status)

    def test_refusals(self):
        """A report or recording whose field has the wrong type is refused, and says where."""
        for path, body in [
            ("report", {"collectionFrames": [{"metrics": [{"name": "m", "tags": []}]}]}),
            ("report", {"collectionFrames": [{"traces": [{"spans": [{"duration": "x"}]}]}]}),
            ("report", {"collectionFrames": [{"traces": [{"spans": {}}]}]}),
            ("report", {"collectionFrames": [{"stackTraces": [{"attributes": {"a": 1}}]}]}),
            ("report", {"collectionFrames": [1]}),
            ("report", b'{"collectionFrames":[{"metrics":[{"value":1e400}]}]}'),
            ("report", b'{"collectionFrames":['),
            ("recordings", {"segments": [{"segmentIndex": 3000000000}]}),
            ("recordings", {"debugIds": {"a": 1}}),
        ]:
            with self.subTest(body=body):
                got = self.c.call("POST", path, body, token=self.c.ingest, status=400)
                self.assertRegex(got["error"], "^Invalid request body: .* at line 1 column ")

    def test_half_an_emoji(self):
        """A string that was cut through a surrogate pair does not cost the report."""
        at = iso(AT)
        self.send(b'{"collectionFrames":[{"metrics":[{"name":"cut\\ud83d","value":1,"recordedAt":"%s"}]}]}' % at.encode())
        found = self.c.call("GET", f"metrics/discover?fromDate={iso(AT - 600)}&toDate={iso(AT + 600)}", scoped=True)
        self.assertEqual([m["name"] for m in found["metrics"]], ["cut\ufffd"])

    def test_ingest(self):
        raw = gzip.compress(json.dumps(frame()).encode())
        self.assertEqual(self.c.call("POST", "report", raw, headers={"Content-Encoding":"gzip"},
                                     token=self.c.ingest), {})
        self.assertEqual({e["endpoint"] for e in self.post("endpoints/grouped")["data"]},
                         {"GET /orders", "UNMATCHED"})
        self.assertEqual(self.post("tasks/grouped")["data"][0]["taskName"], "cleanup")
        spans = {s["name"]:s for s in self.post("spans/search",traceId=HEX)["data"]}
        self.assertEqual(spans["GET /orders"]["statusCode"], 2)
        self.assertEqual(spans["db"]["parentSpanId"], HEX)
        self.assertEqual(spans["find"]["parentSpanId"], UUID(CHILD).hex)
        raw = self.c.call("GET", f"otel/spans/{HEX}/{HEX}?at={iso(AT)}", scoped=True)
        self.assertIn(b"traceway.native.span_id", raw)
        self.assertIn(hashlib.sha256(b"traceway.native.span-id.v1:"+UUID(ROOT).bytes).digest()[:8],raw)
        entry, = self.post("exception-stack-traces")["data"]
        events = self.post("exception-stack-traces/" + entry["exceptionHash"])
        issue, = events["occurrences"]
        owner = events["relatedEntity"]
        self.assertEqual((owner["traceType"],owner["name"],owner["statusCode"],owner["traceId"]),("endpoint","GET /orders",500,HEX))
        self.assertEqual(events["sessionId"],SESSION)
        self.assertEqual(self.post("exception-stack-traces/by-id/"+issue["id"])["relatedEntity"],owner)
        self.assertEqual((issue["traceId"],issue["spanId"],issue["traceType"]),(HEX,HEX,"endpoint"))
        body = {"from":WINDOW["fromDate"],"to":WINDOW["toDate"],"wholeRange":True,
                "queries":[dict(name="orders", groupBy="server_name", aggregation="sum")]}
        response = self.c.call("POST","metrics/query",body,scoped=True)
        self.assertEqual(response["results"][0]["series"]["api"][0]["value"],42)

    def test_recordings(self):
        for segments in ([], [None]*101):
            self.c.call("POST", "recordings", {"segments":segments}, token=self.c.ingest, status=400)
        segment = dict(sessionId=SESSION, segmentIndex=5, events=[None,1,{"type":3}])
        self.c.call("POST","recordings",dict(segments=[None,{},segment]),token=self.c.ingest)
        record = frame()
        f = record["collectionFrames"][0]
        f["stackTraces"][0]["sessionRecordingId"] = "clip"
        f["sessionRecordings"] = [dict(exceptionId="clip", events=[{"type":2}])]
        self.send(record)
        with closing(sqlite3.connect(self.c.directory/"traceway_telemetry.db")) as db:
            for _ in range(60):
                rows = db.execute("SELECT session_id,exception_id,file_path FROM session_recordings ORDER BY segment_index").fetchall()
                if len(rows) == 2:
                    break
                time.sleep(.1)
            self.assertEqual(len(rows),2)
            self.assertEqual(rows[0][1],db.execute("SELECT id FROM exceptions_v2").fetchone()[0])
            self.assertEqual(rows[1][0],SESSION)
            path = self.c.directory / "storage" / rows[1][2]
            self.assertEqual(json.loads(path.read_text())["events"],[{"type":3}])

    def test_session(self):
        self.send(frame())
        self.send(dict(collectionFrames=[dict(sessions=[dict(id=SESSION,startedAt=iso(AT))])]))
        other = self.c.call("POST","projects",dict(name="Second",framework="gin"),scoped=True,status=201)
        self.c.call("POST","report",dict(collectionFrames=[dict(sessions=[
            dict(id=SESSION,startedAt=iso(AT),endedAt=iso(AT+30))])]),token=other["token"])
        with closing(sqlite3.connect(self.c.directory/"traceway_telemetry.db")) as db:
            row, = db.execute("SELECT project_id,duration,client_ip FROM sessions WHERE id=?",(SESSION,))
        self.assertEqual(row,(self.c.project,15000000000,"127.0.0.1"))

    def test_nulls_and_far_dates(self):
        row = dict(name="load", value=1, recordedAt="2026-12-19T10:00:00.5Z", tags={"a": None})
        sessions = [dict(id=f"11111111-2222-4333-8444-{i:012}", attributes={"a": None}, **extra) for i, extra in
                    enumerate(({}, dict(startedAt="0001-01-01T00:00:00Z"), dict(startedAt="9999-12-31T23:59:59Z")))]
        self.send(dict(collectionFrames=[dict(metrics=[row], sessions=sessions, traces=None)], serverName=None))
        self.send(dict(collectionFrames=[dict(metrics=[{**row, "recordedAt": "yesterday"}])]), status=400)

    def test_boundaries(self):
        self.c.call("POST", "report", {}, token=self.c.token, status=401)
        self.send({"metrics":[{}]})
        for item in [None,dict(stackTraces=[None]),dict(sessions=[None]),
                     dict(traces=[dict(recordedAt="not a date")])]:
            self.send(dict(collectionFrames=[frame()["collectionFrames"][0],item]),400)
        self.assertEqual(self.post("spans/search")["pagination"]["total"],0)
        trace = dict(id=ROOT,endpoint="GET /health",statusCode=200,recordedAt=iso(AT))
        self.send(dict(collectionFrames=[dict(traces=[trace])]))
        self.assertEqual(self.post("spans/search")["pagination"]["total"],0)
        self.send(dict(collectionFrames=[dict(traces=[trace]),dict(stackTraces=[
            dict(traceId=ROOT,stackTrace="oops",recordedAt=iso(AT))])]))
        self.assertEqual(self.post("spans/search")["pagination"]["total"],1)

    def bench(self):
        raw = gzip.compress(json.dumps(frame()).encode())
        samples = []
        for _ in range(110):
            start = time.perf_counter_ns()
            self.c.call("POST","report",raw,headers={"Content-Encoding":"gzip"},token=self.c.ingest)
            samples.append((time.perf_counter_ns()-start)/1000)
        self.assertEqual(self.post("tasks/grouped")["data"][0]["count"],110)
        print(statistics.median(samples[10:]),sorted(samples[10:])[94])

    def test_null_scalars(self):
        """JSON.stringify writes NaN that way, and what else is in the report is worth keeping."""
        for kind, item in [("traces", dict(id=ROOT, endpoint="GET /null", duration=1, statusCode=200, bodySize=1, isTask=False,
                                           spans=[dict(id=CHILD, name="db", duration=1)])),
                           ("metrics", dict(name="m", value=1)),
                           ("stackTraces", dict(stackTrace="Error: x", isTask=False, isMessage=False)),
                           ("sessions", dict(id=SESSION, startedAt=iso(AT)))]:
            for field in item:
                report = frame()
                report["collectionFrames"][0][kind].append({**item, field: None})
                with self.subTest(kind=kind, field=field):
                    self.send(report)
            for field in item.get("spans", [{}])[0]:
                report = frame()
                report["collectionFrames"][0][kind].append({**item, "spans": [{**item["spans"][0], field: None}]})
                with self.subTest(kind=kind, field="spans."+field):
                    self.send(report)

    def test_a_small_upload_takes_little_memory(self):
        """Every visitor of an instrumented site can send one."""
        def many(start, item, count, end):
            return gzip.compress(start + b",".join([item]*count) + end)
        spans = b'\x12\x00' * 4_000_000
        def nested(tag, data):
            size, length = len(data), b""
            while size > 127:
                length += bytes([size & 127 | 128])
                size >>= 7
            return tag + length + bytes([size]) + data
        for path, kind, body in [
                ("report", "json", many(b'{"collectionFrames":[', b"{}", 5_000_000, b"]}")),
                ("report", "json", many(b'{"collectionFrames":[{"traces":[', b"{}", 5_000_000, b"]}]}")),
                ("report", "json", many(b'{"collectionFrames":[{"metrics":[', b"null", 5_000_000, b"]}]}")),
                ("otel/v1/traces", "json", many(b'{"resourceSpans":[', b"{}", 6_000_000, b"]}")),
                ("otel/v1/traces", "x-protobuf", gzip.compress(nested(b"\x0a", nested(b"\x12", spans))))]:
            with self.subTest(path=path, size=len(body)):
                self.c.conn.request("POST", "/api/"+path, body, {"Authorization": "Bearer "+self.c.ingest,
                                    "Content-Type": "application/"+kind, "Content-Encoding": "gzip"})
                answer = self.c.conn.getresponse()
                answer.read()
                self.assertIn(answer.status, (400, 413))
        with open(f"/proc/{self.c.pid}/status") as status:
            peak = next(int(line.split()[1]) >> 10 for line in status if line.startswith("VmHWM"))
        self.assertLess(peak, 400)


if __name__ == "__main__":
    if "--bench" in sys.argv:
        Native("bench").debug()
    else:
        unittest.main()
