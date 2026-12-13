"""Verify JS stack symbolication via the upload and issue APIs."""
import json
from pathlib import Path
import statistics
import sys
import time
import unittest

from server import AT, PAGE, WINDOW, fresh, iso, logs

FIXTURE = Path(__file__).resolve().parents[2] / "backend/app/services/testdata/sourcemapcache/simple"
DEBUG = "85314830-023f-4cf1-a267-535f4e37bb17"
STACK = "Error: boom\nanonymous()\n    https://site.test/assets/bundle.js?v=3:1:11"
RESOLVED = "Error: boom\nabcd()\n    tests/fixtures/simple/original.js:2:10"


class Symbols(unittest.TestCase):
    def setUp(self):
        self.c = self.enterContext(fresh())
        self.c.register(framework="react")
        self.token = self.rotate()

    def rotate(self):
        return self.c.call("POST", "projects/source-map-token", scoped=True)["sourceMapToken"]

    def upload(self, name, token=None, status=200):
        source = json.loads((FIXTURE / "minified.js.map").read_text())
        source["debugId"] = DEBUG.upper()
        files = [(name, (FIXTURE / "minified.js").read_text()+"\n//# debugId="+DEBUG),
                 (name+".map", json.dumps(source)), ("ignored.txt", "skip")]
        body = "".join(f'--test\r\nContent-Disposition: form-data; name="files"; filename="{k}"\r\n\r\n{v}\r\n'
                       for k, v in files) + "--test--\r\n"
        response = self.c.call("POST", "sourcemaps/upload", body.encode(), token=token or self.token,
               status=status, headers={"Content-Type":"multipart/form-data; boundary=test"})
        if status == 200:
            self.assertEqual(response, {"uploaded":2})

    def send(self):
        row = dict(recordedAt=iso(AT), stackTrace=STACK, debugIds={"bundle.js":DEBUG})
        self.c.call("POST", "report", dict(collectionFrames=[dict(stackTraces=[row])]), token=self.c.ingest)

    def verify(self, count):
        rows = self.c.call("POST","exception-stack-traces", {**PAGE,**WINDOW}, scoped=True)["data"]
        self.assertEqual([(r["stackTrace"], r["count"]) for r in rows], [(RESOLVED,count)])

    def test_debug_id_and_rotation(self):
        old = self.token
        self.token = self.rotate()
        self.upload("old.js", old, 401)
        self.upload("old.js", self.c.ingest, 401)
        self.upload("other.js")
        self.send()
        self.verify(1)

    def test_replay(self):
        from issues import batch, ID, PATH
        self.upload("renamed.js")
        stack="Error: boom\n    at anonymous (https://site.test/assets/bundle.js?v=3:1:11)"
        session="541cce93-0d44-41c4-8bf5-fef5c0042b8a"
        segments=[dict(sessionId=session,segmentIndex=i,exceptionId=ID,
                       events=[dict(type=3,timestamp=(AT+i)*1000)],
                       logs=[dict(level=level,message=stack)]) for i,level in [(3,"warn"),(1,"ERROR")]]
        self.c.call("POST","recordings",dict(segments=segments,debugIds={"bundle.js":DEBUG}),token=self.c.ingest)
        self.c.call("POST","otel/v1/logs",batch(),token=self.c.ingest)
        def detail(key):
            return self.c.call("POST",PATH+"/"+key,{**WINDOW,**PAGE},scoped=True)
        for _ in range(60):
            item=detail("by-id/"+ID)
            if len(item.get("sessionRecording",{}).get("events",[]))==2:
                break
            time.sleep(.1)
        clip=item["sessionRecording"]
        self.assertEqual([x["message"] for x in clip["logs"]],[RESOLVED,stack])
        self.assertEqual([x["timestamp"] for x in clip["events"]],[(AT+1)*1000,(AT+3)*1000])
        self.assertEqual(detail(item["exception"]["exceptionHash"])["sessionRecording"],clip)

    def test_otel_filename_fallback(self):
        self.upload("bundle.js")
        payload = logs(1)
        payload["resourceLogs"][0]["resource"]["attributes"].append(dict(key="telemetry.sdk.language",value=dict(stringValue="nodejs")))
        row = payload["resourceLogs"][0]["scopeLogs"][0]["logRecords"][0]
        row.update(eventName="exception",attributes=[dict(key="exception.stacktrace",value=dict(stringValue="Error: boom\n    at anonymous (https://site.test/assets/bundle.js?v=3:1:11)"))])
        self.c.call("POST", "otel/v1/logs", payload, token=self.c.ingest)
        self.verify(1)

    def bench(self):
        self.upload("other.js")
        samples = []
        for i in range(110):
            start = time.perf_counter_ns()
            self.send()
            if i>=10:
                samples.append((time.perf_counter_ns()-start)/1000)
        self.verify(110)
        print(statistics.median(samples),sorted(samples)[94])


if __name__ == "__main__":
    if "--bench" in sys.argv:
        Symbols("bench").debug()
    else:
        unittest.main()
