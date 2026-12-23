"""Ingest details that must match the Go backend: OTLP JSON, attribute text, promotion and symbolication rules."""
import json
import time
import unittest
from server import AT, PAGE, SQLITE_TELEMETRY, TRACE, WINDOW, fresh, iso


def kv(key, value):
    if isinstance(value, bool):
        v = dict(boolValue=value)
    elif isinstance(value, int):
        v = dict(intValue=str(value))
    elif isinstance(value, float):
        v = dict(doubleValue=value)
    elif isinstance(value, list):
        v = dict(arrayValue=dict(values=[kv("", x)["value"] for x in value]))
    else:
        v = dict(stringValue=value)
    return dict(key=key, value=v)


def resource(**extra):
    return dict(attributes=[kv("service.name", "orders"), *[kv(k, v) for k, v in extra.items()]])


def spans(items, scope="checkout", **res):
    return dict(resourceSpans=[dict(resource=resource(**res), scopeSpans=[dict(scope=dict(name=scope), spans=items)])])


def span(i, kind=2, name="request", parent=None, trace=TRACE, **attrs):
    item = dict(traceId=trace, spanId=f"{i:016x}", kind=kind, name=name,
                startTimeUnixNano=str(AT * 10**9 + i * 10**6), endTimeUnixNano=str(AT * 10**9 + (i + 5) * 10**6),
                attributes=[kv(k.replace("__", "."), v) for k, v in attrs.items()])
    if parent is not None:
        item["parentSpanId"] = f"{parent:016x}"
    return item


def log_batch(records, scope="checkout", version="", **res):
    return dict(resourceLogs=[dict(resource=resource(**res),
                                   scopeLogs=[dict(scope=dict(name=scope, version=version), logRecords=records)])])


def record(i=0, event="", body="", **attrs):
    item = dict(timeUnixNano=str((AT + i) * 10**9), severityNumber=9, body=dict(stringValue=body),
                attributes=[kv(k, v) for k, v in attrs.items()])
    if event:
        item["eventName"] = event
    return item


class Ingest(unittest.TestCase):
    def setUp(self):
        self.c = self.enterContext(fresh())
        self.c.register()

    def post(self, path, **extra):
        return self.c.call("POST", path, dict(WINDOW, **PAGE, **extra), scoped=True)

    def send(self, signal, body, status=200):
        return self.c.call("POST", "otel/v1/" + signal, body, token=self.c.ingest, status=status)

    def project(self, framework, **settings):
        made = self.c.call("POST", "projects", dict(name=framework, framework=framework), status=201, scoped=True)
        self.c.project, self.c.ingest = made["id"], made["token"]
        if settings:
            self.c.call("PUT", "projects", dict(name=framework, framework=framework, **settings), scoped=True)

    def issues(self):
        out = []
        for group in self.post("exception-stack-traces")["data"]:
            out += self.post("exception-stack-traces/" + group["exceptionHash"])["occurrences"]
        return out

    def logs(self):
        time.sleep(0.2)
        return self.post("logs")["data"]

    def test_enum_names(self):
        rec = record(body="named")
        rec["severityNumber"] = "SEVERITY_NUMBER_ERROR"
        self.send("logs", log_batch([rec]))
        row, = self.logs()
        self.assertEqual((row["severityNumber"], row["severityText"]), (17, "ERROR"))
        item = span(1, http__request__method="GET", http__route="/a")
        item["kind"] = "SPAN_KIND_SERVER"
        item["status"] = dict(code="STATUS_CODE_ERROR")
        self.send("traces", spans([item]))
        found = self.post("spans/search")["data"]
        self.assertEqual([(s["spanKind"], s["statusCode"]) for s in found], [(2, 2)])
        self.assertEqual(self.post("endpoints/grouped")["data"][0]["endpoint"], "GET /a")
        point = dict(timeUnixNano=str(AT * 10**9), asInt="4")
        metric = dict(name="hits", sum=dict(dataPoints=[point], isMonotonic=True,
                                            aggregationTemporality="AGGREGATION_TEMPORALITY_CUMULATIVE"))
        self.send("metrics", dict(resourceMetrics=[dict(resource=resource(), scopeMetrics=[dict(metrics=[metric])])]))

    def test_double_text(self):
        self.send("logs", log_batch([record(two=2.0, big=1e8, small=1.5e-7, ratio=0.25)], **{"host.name": "h"}))
        attrs = self.logs()[0]["logAttributes"]
        self.assertEqual({k: attrs[k] for k in ("two", "big", "small", "ratio")},
                         {"two": "2", "big": "1e+08", "small": "1.5e-07", "ratio": "0.25"})
        rec = record()
        rec["body"] = dict(arrayValue=dict(values=[dict(doubleValue=2.0), dict(stringValue="<a&b>")]))
        self.send("logs", log_batch([rec]))
        self.assertIn('[2,"\\u003ca\\u0026b\\u003e"]', [r["body"] for r in self.logs()])
        self.send("traces", spans([span(1, ratio=3.0)]))
        url = f"spans/traces/{TRACE}/spans/{1:016x}/attributes?at={iso(AT)}"
        self.assertEqual(self.c.call("GET", url, scoped=True)["attributes"]["ratio"], "3")
        point = dict(timeUnixNano=str(AT * 10**9), asDouble=1.0, attributes=[kv("shard", 7.0)])
        gauge = dict(name="load", gauge=dict(dataPoints=[point]))
        self.send("metrics", dict(resourceMetrics=[dict(resource=resource(), scopeMetrics=[dict(metrics=[gauge])])]))
        time.sleep(0.5)
        q = dict(name="load", aggregation="avg", groupBy="shard")
        result = self.c.call("POST", "metrics/query", {"from": iso(AT - 60), "to": iso(AT + 60), "wholeRange": True,
                                                       "queries": [q]}, scoped=True)
        self.assertIn("7", json.dumps(result["results"]))
        self.assertNotIn("7.0", json.dumps(result["results"]))

    def test_client_projects_promote_nothing(self):
        self.project("react")
        self.send("traces", spans([span(1, http__request__method="GET", http__route="/a")]))
        self.assertEqual(self.post("spans/search")["pagination"]["total"], 1)
        self.assertFalse(self.post("endpoints/grouped")["data"])

    def test_promotion_rules(self):
        items = [
            span(1, http__request__method="GET", http__route="/sdk"),
            span(2, trace="2" * 32, http__request__method="GET", http__route="/diag",
                 traceway__collection__source="diagnostic"),
            span(3, kind=1, trace="3" * 32, http__request__method="GET", url__path="/internal",
                 exception__type=""),
            span(4, kind=1, trace="4" * 32, http__request__method="GET", url__path="/failed",
                 exception__message="boom"),
            span(5, trace="5" * 32, http__request__method="GET", http__route="/sse",
                 traceway__is_stream="true", http__response__status_code="500"),
            span(6, trace="6" * 32, http__request__method="GET", http__route="/sse2"),
        ]
        items[5]["attributes"] += [kv("http.response.header.content-type", ["text/event-stream"]),
                                   kv("http.response.body.size", "12")]
        self.send("traces", spans(items[:1], **{"traceway.sdk.name": "@tracewayapp/frontend"}))
        self.send("traces", spans(items[1:]))
        rows = {r["endpoint"]: r for r in self.post("endpoints")["data"]}
        self.assertEqual(sorted(rows), ["GET /internal", "GET /sse", "GET /sse2"])
        self.assertEqual(rows["GET /sse"]["statusCode"], 0)
        streams = {r["endpoint"]: r["isStream"] for r in self.post("endpoints/grouped")["data"]}
        self.assertEqual(streams, {"GET /internal": False, "GET /sse": False, "GET /sse2": True})
        self.assertEqual(rows["GET /sse2"]["bodySize"], 0)

    def test_healthchecks(self):
        self.c.call("PUT", "projects", dict(name="Orders", framework="opentelemetry", dropHealthyHealthchecks=True),
                    scoped=True)
        items = [span(1, http__request__method="GET", http__route="/health"),
                 span(2, kind=3, name="db", parent=1),
                 span(3, kind=5, name="job", parent=1),
                 span(4, kind=3, name="queue", parent=3),
                 span(5, trace="5" * 32, http__request__method="GET", http__route="/healthz"),
                 span(6, trace="5" * 32, kind=1, name="inner", parent=5, exception__message="bad")]
        self.send("traces", spans(items))
        self.assertEqual(self.post("endpoints/grouped")["data"][0]["endpoint"], "GET /healthz")
        self.assertEqual(len(self.post("endpoints/grouped")["data"]), 1)
        self.assertEqual(sorted(s["name"] for s in self.post("spans/search")["data"]),
                         ["inner", "job", "queue", "request"])

    def test_stored_log_stack_is_canonical(self):
        stack = "loadRate@https://x.io/app.js:3:4\nasync*run@https://x.io/app.js:5:6\n@https://x.io/app.js:7:8"
        self.send("logs", log_batch([record(event="exception", **{"exception.type": "Error", "exception.message": "m",
                                                                   "exception.stacktrace": stack})],
                                    **{"telemetry.sdk.language": "webjs"}))
        want = "loadRate()\n    https://x.io/app.js:3:4\nrun()\n    https://x.io/app.js:5:6\n    https://x.io/app.js:7:8"
        self.assertEqual(self.logs()[0]["logAttributes"]["exception.stacktrace"], want)
        issue, = self.issues()
        self.assertEqual(issue["stackTrace"], "Error: m\n" + want)
        self.assertEqual(issue["attributes"]["telemetry.sdk.language"], "webjs")

    def test_span_exception_stacks(self):
        honeycomb = span(1, kind=1, name="exception")
        honeycomb["events"] = [dict(name="exception", timeUnixNano=str(AT * 10**9), attributes=[
            kv("exception.type", "TypeError"), kv("exception.message", "x"),
            kv("exception.structured_stacktrace.urls", ["https://x.io/a.js", "https://x.io/b.js"]),
            kv("exception.structured_stacktrace.functions", ["run", ""]),
            dict(key="exception.structured_stacktrace.lines", value=dict(arrayValue=dict(values=[
                dict(intValue="3"), dict(intValue="9")]))),
            dict(key="exception.structured_stacktrace.columns", value=dict(arrayValue=dict(values=[
                dict(intValue="4"), dict(intValue="1")]))),
            kv("traceway.exception.id", "00000000-0000-0000-0000-000000000000"),
            kv("session.id", "00000000-0000-0000-0000-000000000000")])]
        android = span(2, kind=1, name="crash", trace="2" * 32)
        android["events"] = [dict(name="exception", timeUnixNano=str(AT * 10**9), attributes=[
            kv("exception.type", "java.lang.IllegalStateException"),
            kv("exception.structured_stacktrace.classes", ["com.a.Main", "com.a.Run"]),
            kv("exception.structured_stacktrace.methods", ["go", "run"]),
            kv("exception.structured_stacktrace.source_files", ["Main.kt", "Run.kt"]),
            dict(key="exception.structured_stacktrace.lines", value=dict(arrayValue=dict(values=[
                dict(intValue="12"), dict(intValue="0")])))])]
        self.send("traces", spans([honeycomb, android], **{"cloudflare.script_version.id": "abc-7"}))
        stacks = {i["traceId"]: i for i in self.issues()}
        first = stacks[TRACE]
        self.assertEqual(first["stackTrace"],
                         "TypeError: x\nrun()\n    https://x.io/a.js:3:4\n    https://x.io/b.js:9:1")
        self.assertNotEqual(first["id"], "00000000-0000-0000-0000-000000000000")
        self.assertNotIn("sessionId", first)
        self.assertEqual(first["appVersion"], "7")
        self.assertEqual(stacks["2" * 32]["stackTrace"],
                         "java.lang.IllegalStateException\n\tat com.a.Main.go(Main.kt:12)\n\tat com.a.Run.run(Run.kt)")

    def test_client_resource_on_issues_and_sessions(self):
        self.project("react")
        session = "8f9c7a1e-2b3d-4c5e-9f60-718293a4b5c6"
        res = {"browser.name": "Firefox", "service.instance.id": "tab-1", "host.name": "h",
               "telemetry.sdk.language": "webjs"}
        self.send("logs", log_batch([
            record(event="session.start", **{"session.id": session}),
            record(1, event="exception", **{"exception.type": "Error", "exception.message": "m",
                                            "session.id": session}),
        ], scope="@tracewayapp/frontend", version="2.4.0", **res))
        issue, = self.issues()
        self.assertEqual(issue["attributes"]["browser.name"], "Firefox")
        self.assertEqual(issue["attributes"]["service.instance.id"], "tab-1")
        self.assertNotIn("host.name", issue["attributes"])
        self.assertEqual(issue["sessionId"], session)
        found = self.c.call("POST", "sessions", dict(WINDOW, **PAGE), scoped=True)["data"]
        attrs = found[0]["attributes"]
        self.assertEqual((attrs["traceway.sdk.name"], attrs["traceway.sdk.version"]),
                         ("@tracewayapp/frontend", "2.4.0"))

    def test_nil_ids_and_overflowing_session_time(self):
        nil = "00000000-0000-0000-0000-000000000000"
        rec = record(event="exception", **{"exception.type": "E", "traceway.exception.id": nil, "session.id": nil})
        start = record(event="session.start", **{"session.id": "11111111-2222-4333-8444-555555555555"})
        start["timeUnixNano"] = str(2**64 - 1)
        self.send("logs", log_batch([rec, start]))
        issue, = self.issues()
        self.assertNotEqual(issue["id"], nil)
        self.assertNotIn("sessionId", issue)
        found = self.c.call("POST", "sessions", dict(fromDate=iso(time.time() - 300), toDate=iso(time.time() + 300),
                                                     **PAGE), scoped=True)["data"]
        self.assertEqual(len(found), 1)

    def test_histogram_as_protojson_writes_it(self):
        point = dict(timeUnixNano=str(AT * 10**9), count="3", sum=6.0, bucketCounts=["1", "2.0", 0], explicitBounds=[1, 5],
                     attributes=None)
        metric = dict(name="wait", unit="ms", histogram=dict(dataPoints=[point],
                                                             aggregationTemporality="AGGREGATION_TEMPORALITY_DELTA"))
        self.send("metrics", dict(resourceMetrics=[dict(resource=resource(), scopeMetrics=[dict(metrics=[metric])])]))
        time.sleep(0.5)
        result = self.c.call("POST", "metrics/query", {"from": iso(AT - 60), "to": iso(AT + 60), "wholeRange": True,
                                                       "queries": [dict(name="wait.count", aggregation="sum")]}, scoped=True)
        self.assertIn('"value": 3', json.dumps(result["results"]))
        twice = dict(resourceMetrics=[dict(scopeMetrics=[dict(metrics=[dict(gauge={}, sum={})])])])
        refusal = self.send("metrics", twice, status=400)
        self.assertIn("oneof opentelemetry.proto.metrics.v1.Metric.data is already set", refusal["error"])

    def test_a_far_time_costs_no_other_record(self):
        far = record(body="far")
        for nanos in (2**63, 2**64 - 1, 10413792000 * 10**9):
            far["timeUnixNano"] = str(nanos)
            self.send("logs", log_batch([record(body=str(nanos)), far]))
            self.assertIn(str(nanos), [r["body"] for r in self.logs()])

    def test_a_span_without_a_time_in_a_long_export(self):
        items = [span(i + 1) for i in range(101)]
        for i, item in enumerate(items):
            item["startTimeUnixNano"] = str((AT - (i + 2) * 86400) * 10**9)
        items[-1]["startTimeUnixNano"] = "0"
        self.send("traces", spans(items))

    def test_metric_tags(self):
        point = dict(timeUnixNano=str(AT * 10**9), asDouble=1.0, attributes=[kv("server_name", "point")])
        gauge = dict(name="load", gauge=dict(dataPoints=[point]))
        res = resource(**{"host.name": "", "cloud.region": "eu"})
        self.send("metrics", dict(resourceMetrics=[dict(resource=res, scopeMetrics=[dict(metrics=[gauge])])]))
        time.sleep(0.5)
        q = dict(name="load", aggregation="avg", groupBy="server_name")
        result = self.c.call("POST", "metrics/query", {"from": iso(AT - 60), "to": iso(AT + 60), "wholeRange": True,
                                                       "queries": [q]}, scoped=True)
        self.assertIn("orders", json.dumps(result["results"]))
        self.assertNotIn("point", json.dumps(result["results"]))
        for key, values in (("host.name", []), ("cloud.region", ["eu"])):
            found = self.c.call("GET", f"metrics/discover/tags?name=load&key={key}&from={iso(AT - 60)}&to={iso(AT + 60)}",
                                scoped=True)
            self.assertEqual(found["values"], values, key)

    def test_ai_calls(self):
        fields = [kv("gen_ai.request.model", "m"), kv("gen_ai.usage.input_tokens", "9"),
                  kv("gen_ai.usage.output_tokens", 3), kv("gen_ai.response.finish_reasons", ["stop", "length"]),
                  kv("gen_ai.completion", json.dumps({"choices": [{"message": {"tool_calls": [
                      {"function": {"name": "a,b"}}, {"function": {}}, {"function": {"name": " a,b "}}]}}]}))]
        item = span(1, kind=3, name="chat")
        item["attributes"] = fields
        self.send("traces", spans([item]))
        call, = self.post("ai-traces/trace?traceName=chat")["data"]
        detail = self.post("ai-traces/" + call["id"], recordedAt=call["recordedAt"])["aiTrace"]
        self.assertEqual((detail["inputTokens"], detail["outputTokens"], detail["totalTokens"]), (0, 3, 3))
        self.assertEqual(detail["finishReason"], "stop,length")
        self.assertEqual(detail["toolNames"], ["ab"])
        self.assertEqual(detail["toolCallCount"], 3)
        conversations = self.post("ai-conversations/grouped")["data"]
        self.assertEqual(conversations[0]["conversationId"], "12345678-90ab-cdef-1234-567890abcdef")

    def test_sdk_config(self):
        import hashlib
        import struct
        from uuid import uuid4
        self.project("react")

        def sdk(method, path, body=None, status=200):
            return self.c.call(method, "sdk-config/" + path, body, status=status, scoped=True)

        def field(number, data):
            return bytes([8 * number + 2, len(data)]) + data

        version = dict(all=[dict(key="service.version", op="version", value=">=2.4")])
        sdk("POST", "rules", dict(name="V", conditions=version, settings=dict(
            triggers=[], signals=dict(console=dict(mode="buffer")))), 201)
        both = dict(all=[dict(key="service.version", op="version", value=">=2.1,<3,!=2.6")])
        sdk("POST", "rules", dict(name="R", conditions=both, settings=dict(signals=dict(network=dict(mode="off")))), 201)

        def preview(v):
            return sdk("POST", "preview", dict(attributes={"service.version": v}))
        beta = preview("2.4.1-beta")
        self.assertEqual(len(beta["matchedRules"]), 2)
        self.assertEqual(len(preview("2.6")["matchedRules"]), 1)
        self.assertEqual(len(preview("2.3")["matchedRules"]), 1)
        doc = '{"schemaVersion":1,"signals":{"network":{"mode":"off"},"console":{"mode":"buffer"}}}'
        self.assertEqual(beta["configHash"], hashlib.sha256(doc.encode()).hexdigest())

        listed = dict(all=[dict(key="ratio", op="eq", value="2"),
                           dict(key="list", op="eq", value='["5","\\u003ca\\u003e","1e+08"]')])
        sdk("POST", "rules", dict(name="D", conditions=listed, settings=dict(signals=dict(errors=dict(mode="off")))), 201)
        uid = uuid4()
        double = b"\x21" + struct.pack("<d", 2.0)
        array = field(5, b"".join(field(1, v) for v in [b"\x18\x05", field(1, b"<a>"), b"\x21" + struct.pack("<d", 1e8)]))
        attrs = field(1, field(1, b"ratio") + field(2, double)) + field(1, field(1, b"list") + field(2, array))
        poll = field(1, uid.bytes) + field(3, attrs) + b"\x20\x02"
        raw = self.c.call("POST", "otel/v1/opamp", poll, token=self.c.ingest,
                          headers={"Content-Type": "application/x-protobuf"})
        self.assertIn(b'"errors":{"mode":"off"}', raw)


    @unittest.skipUnless(SQLITE_TELEMETRY, "reads the SQLite telemetry database")
    def test_locked_store_answers_503(self):
        import sqlite3
        lock = sqlite3.connect(self.c.directory / "traceway_telemetry.db", timeout=1, isolation_level=None)
        lock.execute("BEGIN EXCLUSIVE")
        try:
            for signal, body in (("traces", spans([span(1)])), ("logs", log_batch([record(body="x")]))):
                self.send(signal, body, status=503)
                self.assertEqual(self.c.last_headers["Retry-After"], "2")
        finally:
            lock.execute("ROLLBACK")
            lock.close()
        self.send("traces", spans([span(1)]))


class Country(unittest.TestCase):
    def test_header_country_dimension(self):
        c = self.enterContext(fresh(GEOIP_COUNTRY_HEADER="CF-IPCountry", CLIENT_METRICS_FLUSH_SECONDS="1"))
        c.register(framework="react")
        point = dict(timeUnixNano=str(AT * 10**9), count="1", sum=25, min=25, max=25, explicitBounds=[25],
                     bucketCounts=["1", "0"])
        metric = dict(name="app.start.duration", histogram=dict(aggregationTemporality=1, dataPoints=[point]))
        for code in ("de", "XX"):
            c.call("POST", "otel/v1/metrics", dict(resourceMetrics=[dict(resource=resource(),
                   scopeMetrics=[dict(metrics=[metric])])]), token=c.ingest, headers={"CF-IPCountry": code})
        q = dict(name="app.start.duration", aggregation="count", groupBy="country")
        for _ in range(70):
            series = c.call("POST", "metrics/query", {"from": iso(AT - 120), "to": iso(AT + 120), "wholeRange": True,
                                                      "queries": [q]}, scoped=True)["results"][0]["series"]
            if series:
                break
            time.sleep(0.2)
        self.assertEqual({k: v[0]["value"] for k, v in series.items()}, {"DE": 1, "(empty)": 1})


class Retrace(unittest.TestCase):
    def test_stored_android_record_is_retraced(self):
        from pathlib import Path
        r8 = Path(__file__).resolve().parents[2] / "backend/app/symbolicator/android/fixtures/r8"
        build = "6A8CB813-45F6-3652-AD33-778FD1EAB196"
        c = self.enterContext(fresh())
        c.register(framework="android")
        token = c.call("POST", "projects/source-map-token", scoped=True)["sourceMapToken"]
        body = (f'--t\r\nContent-Disposition: form-data; name="files"; filename="mapping.txt"\r\n\r\n'
                f'{(r8 / "mapping.txt").read_text()}\r\n--t\r\nContent-Disposition: form-data; '
                f'name="proguard_uuid"\r\n\r\n{build}\r\n--t--\r\n')
        c.call("POST", "symbols/upload", body.encode(), token=token,
               headers={"Content-Type": "multipart/form-data; boundary=t"})
        frames = "\tat a.a.a(SourceFile:2)\n\tat com.example.demo.Main.main(SourceFile:3)"
        rec = record(event="exception", **{"exception.type": "a.b", "exception.message": "declined",
                                           "exception.stacktrace": frames})
        c.call("POST", "otel/v1/logs", log_batch([rec], **{"telemetry.sdk.language": "kotlin",
                                                           "app.debug.proguard_uuid": build}), token=c.ingest)
        time.sleep(0.2)
        stored = c.call("POST", "logs", dict(WINDOW, **PAGE), scoped=True)["data"][0]["logAttributes"]
        self.assertEqual(stored["exception.type"], "com.example.demo.PaymentDeclinedException")
        self.assertTrue(stored["exception.stacktrace"].startswith("\tat com.example.demo.Checkout.chargeCard("))
        group, = c.call("POST", "exception-stack-traces", dict(WINDOW, **PAGE), scoped=True)["data"]
        self.assertTrue(group["stackTrace"].startswith("com.example.demo.PaymentDeclinedException: declined\n"))
        issue, = c.call("POST", "exception-stack-traces/" + group["exceptionHash"], dict(WINDOW, **PAGE),
                        scoped=True)["occurrences"]
        self.assertEqual(issue["attributes"]["exception.type"], "com.example.demo.PaymentDeclinedException")
        self.assertEqual(issue["attributes"]["telemetry.sdk.language"], "kotlin")


if __name__ == "__main__":
    unittest.main()
