"""Milliseconds per upload of each kind on an idle server, each big enough to show rows stored one statement at a time."""
import random
import time
import uuid
from server import fresh, iso


def text(k, v):
    return dict(key=k, value=dict(stringValue=str(v)))


def texts(**fields):
    return [text(k.replace("__", "."), v) for k, v in fields.items()]


RESOURCE = dict(attributes=texts(service__name="orders"))
FRAMES = 1500
dice = random.Random(1)


def now():
    return str(time.time_ns()-10**10)


def digits(n):
    return "%0*x" % (n, dice.getrandbits(n*4))


def failure(i):
    return texts(exception__type=f"E{i % 9}", exception__message="m", exception__stacktrace=f"E: m\n at f{i % 9} (a.js:{i % 9}:1)")


def spans(**fields):
    def make():
        rows = [{**dict(traceId=digits(32), spanId=digits(16), name=f"s{i}", startTimeUnixNano=now(), endTimeUnixNano=now()),
                 **{k: v(i) if callable(v) else v for k, v in fields.items()}} for i in range(500)]
        return "otel/v1/traces", dict(resourceSpans=[dict(resource=RESOURCE, scopeSpans=[dict(spans=rows)])])
    return make


def logs(count, **fields):
    def make():
        rows = [{**dict(timeUnixNano=now()), **{k: v(i) if callable(v) else v for k, v in fields.items()}} for i in range(count)]
        return "otel/v1/logs", dict(resourceLogs=[dict(resource=RESOURCE, scopeLogs=[dict(logRecords=rows)])])
    return make


def histograms():
    points = [dict(startTimeUnixNano=now(), timeUnixNano=now(), count="3", sum=30, bucketCounts=["1", "1", "1"],
                   explicitBounds=[5, 15], attributes=texts(room=i)) for i in range(300)]
    metric = dict(name="lat", unit="ms", histogram=dict(aggregationTemporality=1, dataPoints=points))
    return "otel/v1/metrics", dict(resourceMetrics=[dict(resource=RESOURCE, scopeMetrics=[dict(metrics=[metric])])])


def report():
    at = iso(time.time())
    return "report", dict(appVersion="1", serverName="a", collectionFrames=[dict(
        traces=[dict(id=str(uuid.uuid4()), endpoint=f"GET /{i}", duration=10**6, statusCode=200, recordedAt=at,
                     spans=[dict(id=str(uuid.uuid4()), name="q", startTime=at, duration=1000)]) for i in range(250)],
        stackTraces=[dict(stackTrace=f"Error{i}: x\n  at a.js:{i}", recordedAt=at) for i in range(100)],
        metrics=[dict(name="m", value=i, recordedAt=at, tags=dict(i=str(i))) for i in range(300)])])


def profile():
    dictionary = dict(
        stringTable=["", "cpu", "ns", "main.go"]+[f"f{i}" for i in range(FRAMES)],
        functionTable=[{}]+[dict(nameStrindex=i+4, filenameStrindex=3) for i in range(FRAMES)],
        locationTable=[{}]+[dict(lines=[dict(functionIndex=i+1, line=str(i))]) for i in range(FRAMES)],
        stackTable=[{}]+[dict(locationIndices=[i+1]) for i in range(FRAMES)])
    samples = [dict(stackIndex=i+1, values=["5"]) for i in range(FRAMES)]
    one = dict(sampleType=dict(typeStrindex=1, unitStrindex=2), timeUnixNano=now(), durationNano=str(10**9), samples=samples)
    return "otel/v1development/profiles", dict(dictionary=dictionary, resourceProfiles=[dict(
        resource=RESOURCE, scopeProfiles=[dict(profiles=[one])])])


KINDS = {
    "500 logs": logs(500, body=dict(stringValue="x")),
    "500 inner spans": spans(kind=1, parentSpanId=lambda i: digits(16)),
    "500 endpoints": spans(kind=2, attributes=lambda i: texts(http__request__method="GET", http__route=f"/{i % 20}")),
    "500 tasks": spans(kind=5),
    "500 AI calls": spans(kind=3, attributes=texts(gen_ai__request__model="m", openinference__span__kind="LLM", input__value="hi")),
    "500 span errors": spans(kind=2, events=lambda i: [dict(timeUnixNano=now(), name="exception", attributes=failure(i))]),
    "300 log errors": logs(300, eventName="exception", attributes=failure),
    "100 sessions": logs(100, eventName="session.start", attributes=lambda i: texts(session__id=uuid.uuid4())),
    "300 histograms": histograms,
    "native report": report,
    "1500 samples": profile,
}

if __name__ == "__main__":
    with fresh() as c:
        c.register()
        c.conn.timeout = 60
        for name, make in KINDS.items():
            taken = []
            for _ in range(5):
                path, body = make()
                start = time.time()
                c.call("POST", path, body, token=c.ingest)
                taken.append(1000*(time.time()-start))
            print(f"{name:16} {sorted(taken)[2]:6.0f} ms")
