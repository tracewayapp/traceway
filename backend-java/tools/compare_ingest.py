#!/usr/bin/env python3
"""Sends the same telemetry to the Go server and to this one, and compares what they answer and store.

    tools/compare_ingest.py GO_BINARY [JAVA_BINARY] [--seed N] [--rounds N] [--keep DIR] [--show N]

The Go server registers the projects; the other one starts on a copy of its databases, so ids and tokens are the same on
both sides. Compared are every response, every table of the telemetry database, the metric registry, and the stored files.
Values a server makes up itself (random ids, its own clock) are compared by form only.
"""
import argparse
import base64
from collections import Counter
from contextlib import contextmanager
from datetime import datetime, timezone
import gzip
import hashlib
from http.client import HTTPConnection
import json
import os
from pathlib import Path
import random
import re
import shutil
import socket
import sqlite3
import struct
import subprocess
import tempfile
import time

from otlp import REQUESTS, encode

FRAMEWORKS = ["opentelemetry", "react", "flutter", "android", "ios", "react-native", "gin", "opentelemetry"]
SETTINGS = dict(name="Tuned", framework="opentelemetry", dropHealthyHealthchecks=True, healthcheckPaths=["/orders/17", "/api/*"],
                aiFlaggedTerms=["hello", "What the"], aiFlaggedLanguages=[])
SECRET = "compare-ingest-secret-of-32-characters-or-more"
UUID = re.compile(r"[0-9a-f]{8}-?[0-9a-f]{4}-?([0-9a-f])[0-9a-f]{3}-?[0-9a-f]{4}-?[0-9a-f]{12}")
TIME = re.compile(r"\d{4}-\d\d-\d\d[ T]\d\d:\d\d:\d\d(?:\.\d+)?(?:Z|[+-]\d\d:?\d\d)?(?: UTC)?")


# ---- payloads

class Payloads:
    def __init__(self, seed, now):
        self.r = random.Random(seed)
        self.now = now
        self.seed = seed
        self.traces = [self.hexid(16) for _ in range(12)]
        self.sessions = [self.uuid() for _ in range(8)]
        self.segments = 0

    def hexid(self, size):
        return bytes(self.r.randrange(256) for _ in range(size)).hex()

    def uuid(self):
        h = self.hexid(16)
        return f"{h[:8]}-{h[8:12]}-4{h[13:16]}-a{h[17:20]}-{h[20:]}"

    def maybe(self, p=.5):
        return self.r.random() < p

    def pick(self, *options):
        return self.r.choice(options)

    def nanos(self):
        # Never the server's own minute, so that a stored "now" can be told from a sent time.
        base = (self.now - self.r.randrange(900, 7200)) * 10**9 + self.r.randrange(10**9)
        return self.pick(base, base, base, base // 1000 * 1000, base // 10**9 * 10**9)

    def text(self):
        return self.pick("", "a", "Checkout", "naïve café", "日本語", "tab\there", 'quote " and \\', "<b>&amp;</b>", "line\nbreak",
                         "\u2028sep", "emoji 🚀", "nul\u0000byte", "x" * 300, "5", "true", " spaced ", "\u007f")

    def any(self, depth=0):
        kind = self.r.randrange(9 if depth < 2 else 6)
        if kind < 2:
            return dict(stringValue=self.text())
        if kind == 2:
            return dict(intValue=str(self.pick(0, 1, -5, 2**63 - 1, -2**63, 1700000000)))
        if kind == 3:
            return dict(doubleValue=self.pick(0, 1.5, -0.0, 1e21, 1e-7, 123456789.125, 1 / 3, 100.0, 1e20, 5e-324))
        if kind == 4:
            return dict(boolValue=self.maybe())
        if kind == 5:
            return dict(bytesValue=base64.b64encode(self.pick(b"", b"abc", b"\x01\x02")).decode())
        if kind == 6:
            return {}
        values = [self.any(depth + 1) for _ in range(self.r.randrange(4))]
        if kind == 7:
            return dict(arrayValue=dict(values=values))
        return dict(kvlistValue=dict(values=[dict(key=self.pick("b", "a", "é", "<k>"), value=v) for v in values]))

    def attrs(self, pool, count=6, noise=.15):
        """Some of the pool's keys, with now and then a value of a type nobody expects there."""
        out = []
        for key in self.r.sample(sorted(pool), min(count, len(pool))):
            value = self.r.choice(pool[key])
            if self.r.random() < noise:
                value = self.any()
            elif isinstance(value, bool):
                value = dict(boolValue=value)
            elif isinstance(value, int):
                value = dict(intValue=str(value))
            elif isinstance(value, float):
                value = dict(doubleValue=value)
            elif isinstance(value, list):
                value = dict(arrayValue=dict(values=[dict(intValue=str(v)) if isinstance(v, int) else dict(stringValue=v) for v in value]))
            else:
                value = dict(stringValue=value)
            out.append(dict(key=key, value=value))
        if out and self.maybe(.1):
            out.append(dict(self.r.choice(out)))
        if self.maybe(.1):
            out.append(dict(key=self.pick("", "no.value", "session.id")))
        return out

    def resource(self):
        pool = {
            "service.name": ["checkout", "web", "日本"], "service.version": ["1.4.2", "2.0.0-rc.1"], "service.instance.id": ["i-1"],
            "telemetry.sdk.language": ["webjs", "nodejs", "java", "dart", "swift", "go", "Android", "python"],
            "cloudflare.script_version.id": ["a-b-c1d2", "plain"], "app.debug.proguard_uuid": [self.uuid()],
            "session.id": self.sessions + [self.sessions[0].upper(), self.sessions[1].replace("-", ""), "not-a-uuid"],
            "traceway.sdk.name": ["@tracewayapp/frontend", "traceway-ios"], "host.name": ["h1"], "os.type": ["linux"], "os.name": ["iOS", "Android"],
            "browser.name": ["Chrome", "Safari"], "browser.mobile": [True, False], "browser.brands": [["a", "b"]], "user.id": ["u1", "u2"],
            "device.model.name": ["Pixel 8"], "deployment.environment.name": ["production"], "k8s.pod.name": ["p-1"], "process.pid": [42],
            "traceway.debug_ids": ['{"app.js":"85314830-023f-4cf1-a267-535f4e37bb17"}', "{bad"], "custom": ["x"],
            "traceway.metrics.aggregated": ["true", "client"], "user_agent.original": ["Mozilla/5.0"], "country": ["RS"],
            "traceway.capture.ids": ["c1,c2"],
        }
        return dict(attributes=self.attrs(pool, self.r.randrange(0, 12), .05), **({"droppedAttributesCount": 3} if self.maybe(.1) else {}))

    def scope(self):
        scope = dict(name=self.pick("checkout", "@opentelemetry/instrumentation-http", "next.js", "@tracewayapp/frontend", "traceway-flutter", ""))
        if self.maybe():
            scope["version"] = self.pick("1.0.0", "2.3.4")
        if self.maybe(.3):
            scope["attributes"] = self.attrs({"scope.a": ["b"], "session.id": [self.sessions[0].upper()], "traceway.debug_ids": ["{}"]}, 2)
        return scope

    def stack(self):
        return self.pick(
            "TypeError: x is not a function\n    at pay (https://cdn.example.com/app.js:1:2345)\n    at https://cdn.example.com/app.js:10:7",
            "pay@https://cdn.example.com/app.js:1:2345\n@https://cdn.example.com/app.js:22:1",
            "java.lang.IllegalStateException: bad 12345\n\tat com.shop.Pay.run(Pay.java:42)\n\tat a.b.c(Unknown Source:3)\nCaused by: java.io.IOException: gone\n\t... 12 more",
            "Traceback (most recent call last):\n  File \"/srv/app/main.py\", line 3, in <module>\nValueError: 10.0.0.1:80 me@example.com",
            "main.pay()\n\t/home/u/app/main.go:12 +0x1f\ngoroutine 17 [running]:",
            "#0      Cart.pay (package:shop/cart.dart:12:5)\n#1      main (package:shop/main.dart:3:1)",
            "0   Shop  0x0000000104a3c1f0 Shop + 49648\n1   UIKitCore  0x000000018a1 0x18a000000 + 123", "one line", "")

    def exception(self, noise=.05):
        return self.attrs({
            "exception.type": ["TypeError", "java.lang.IllegalStateException", "NativeCrash", "AppHang", "ApplicationNotResponding", ""],
            "exception.message": ["x is not a function", "user 123456 at 10.1.2.3", "id 8d1c1a1e-0d0b-4d0a-9a53-2b8dfe6a0001", ""],
            "exception.stacktrace": [self.stack(), self.stack()], "exception.escaped": [True, "False"],
            "traceway.exception.id": [self.uuid(), "nope"], "traceway.is_message": [True, False, "true"],
            "exception.structured_stacktrace.urls": [["https://a/app.js", "b.js"]],
            "exception.structured_stacktrace.functions": [["pay"]], "exception.structured_stacktrace.lines": [[1, 0]],
            "exception.structured_stacktrace.columns": [[5]], "exception.structured_stacktrace.classes": [["com.a.B", "C"]],
            "exception.structured_stacktrace.methods": [["run"]], "exception.structured_stacktrace.source_files": [["B.kt", "C.kt"]],
            "session.id": self.sessions, "traceway.debug_ids": ['{"app.js":"85314830-023f-4cf1-a267-535f4e37bb17"}'],
        }, self.r.randrange(1, 9), noise)

    def http(self):
        return self.attrs({
            "http.request.method": ["GET", "POST"], "http.method": ["PUT"], "http.route": ["/orders/:id", "/", "/*", "orders", "/health"],
            "url.path": ["/orders/17", "/healthz", ""], "http.response.status_code": [200, 404, 500, 101, 99999], "http.status_code": [201],
            "http.response.body.size": [512, 2**40], "http.response_content_length": [7], "client.address": ["203.0.113.7"],
            "net.peer.ip": ["198.51.100.2"], "traceway.is_stream": [True], "user_agent.original": ["curl/8", "kube-probe/1.30"],
            "http.response.header.content-type": ["text/event-stream", ["Text/Event-Stream; charset=utf-8"], ["application/json"]],
            "session.id": self.sessions, "exception.message": ["boom"], "traceway.collection.source": ["diagnostic"],
        }, self.r.randrange(1, 10), .05)

    def ai(self):
        openai = json.dumps(dict(choices=[dict(message=dict(tool_calls=[dict(function=dict(name="find, it")), dict(function=dict(name="pay"))]))]))
        anthropic = json.dumps(dict(content=[dict(type="tool_use", name="search"), dict(type="text", text="shit happens")]))
        messages = json.dumps([dict(role="assistant", parts=[dict(type="tool_call", name="lookup"), dict(type="text", content="damn")])])
        pool = {
            "gen_ai.request.model": ["gpt-5"], "gen_ai.response.model": ["gpt-5-2026"], "gen_ai.system": ["openai"], "gen_ai.provider.name": ["anthropic"],
            "gen_ai.operation.name": ["chat", "execute_tool"], "gen_ai.tool.name": ["a, b"], "gen_ai.usage.input_tokens": [120], "gen_ai.usage.output_tokens": [30],
            "gen_ai.usage.total_tokens": [151], "gen_ai.usage.cache_read.input_tokens": [5], "gen_ai.usage.reasoning_tokens": [6],
            "gen_ai.usage.input_cost": [.0012, 1], "gen_ai.usage.output_cost": [.1], "gen_ai.usage.total_cost": [.3], "trace.name": ["agent run"],
            "gen_ai.prompt": ["What the fuck?", "Hi"], "gen_ai.completion": [openai, anthropic, messages, "plain", '{"content":5}'], "user.id": ["u1"],
            "gen_ai.input.messages": [messages], "gen_ai.output.messages": [messages], "gen_ai.response.finish_reasons": [["stop", "length"], "stop"],
            "gen_ai.conversation.id": ["conv-1"], "session.id": self.sessions, "trace.input": ["in"], "span.output": ["out"], "temperature": [.5],
        }
        inference = {
            "openinference.span.kind": ["LLM", "LLM", "LLM", "AGENT"], "llm.model_name": ["claude"], "llm.provider": ["anthropic"], "llm.token_count.prompt": [9],
            "llm.token_count.completion": [4], "llm.token_count.total": [13], "llm.cost.total": [.02], "input.value": ["in"], "output.value": ["out"],
            "llm.input_messages.0.message.role": ["user"], "llm.input_messages.0.message.content": ["hello"],
            "llm.input_messages.7.message.role": ["tool"], "llm.input_messages.7.message.tool_call_id": ["c1"], "llm.input_messages.7.message.content": ["42"],
            "llm.output_messages.0.message.role": ["assistant"], "llm.output_messages.0.message.contents.1.message_content.text": ["<ok> & done"],
            "llm.output_messages.0.message.contents.0.message_content.image.image.url": ["https://i/1.png"],
            "llm.output_messages.0.message.tool_calls.0.tool_call.function.name": ["pay"],
            "llm.output_messages.0.message.tool_calls.0.tool_call.function.arguments": ['{"a":1}'],
            "llm.output_messages.0.message.tool_calls.0.tool_call.id": ["t1"], "llm.finish_reason": ["stop"], "user.id": ["u2"], "metadata": ["{}"],
        }
        return self.attrs(pool if self.maybe() else inference, self.r.randrange(4, 18), .04)

    def span(self, known):
        start = self.nanos()
        span = dict(traceId=self.r.choice(self.traces), spanId=self.hexid(8), name=self.pick("pay", "GET /orders", "HTTP GET", "", "日本", "send"),
                    kind=self.r.randrange(6), startTimeUnixNano=str(start), endTimeUnixNano=str(start + self.pick(0, 1, 45_200_000, 3 * 10**9, -5)))
        if known and self.maybe(.6):
            parent = self.r.choice(known)
            span["traceId"], span["parentSpanId"] = parent["traceId"], parent["spanId"]
        elif self.maybe(.1):
            span["parentSpanId"] = self.pick("0" * 16, self.hexid(8))
        attributes = self.pick(self.http, self.http, self.ai, self.exception,
                               lambda: self.attrs({"db.system": ["postgresql"], "console.command": ["app:run"], "n": [5], "f": [1.5]}, 3))()
        if attributes:
            span["attributes"] = attributes
        if self.maybe(.3):
            span["events"] = [dict(name=self.pick("exception", "exception", "retry"), timeUnixNano=str(self.nanos()), attributes=self.exception())
                              for _ in range(self.r.randrange(1, 3))]
        if self.maybe(.2):
            span["links"] = [dict(traceId=self.hexid(16), spanId=self.hexid(8), attributes=self.attrs({"l": ["v"]}, 1), traceState="a=b", flags=1)]
        if self.maybe(.4):
            span["status"] = dict(code=self.r.randrange(3), message=self.pick("", "failed"))
        if self.maybe(.3):
            span["flags"] = self.pick(1, 256, 768, 257)
        if self.maybe(.1):
            span.update(traceState="k=v", droppedAttributesCount=2, droppedEventsCount=1, droppedLinksCount=4)
        if self.maybe(.04):
            span.update(self.pick(dict(traceId="0" * 32), dict(spanId="0" * 16), dict(traceId=""), dict(spanId="ab"),
                                  dict(startTimeUnixNano="0"), dict(startTimeUnixNano="0", endTimeUnixNano="0"), dict(endTimeUnixNano="0")))
        known.append(span)
        return span

    def spans(self):
        known = []
        return dict(resourceSpans=[dict(resource=self.resource(), **self.schema(), scopeSpans=[
            dict(scope=self.scope(), **self.schema(), spans=[self.span(known) for _ in range(self.r.randrange(1, 6))])
            for _ in range(self.r.randrange(1, 3))]) for _ in range(self.r.randrange(1, 3))])

    def schema(self):
        return dict(schemaUrl="https://opentelemetry.io/schemas/1.30.0") if self.maybe(.3) else {}

    def record(self):
        at = self.nanos()
        started = self.now - self.r.randrange(7200, 9000)
        event = self.pick("", "", "exception", "exception", "traceway.message", "session.start", "session.end", "traceway.session.update",
                          "browser.web_vital", "browser.long_task", "browser.route_timing", "browser.navigation_timing", "browser.console", "page_view")
        record = dict(timeUnixNano=str(at), severityNumber=self.r.randrange(25), attributes=[])
        if event == "exception":
            record["attributes"] = self.exception()
        elif event.startswith("browser."):
            record["attributes"] = self.attrs({
                "browser.web_vital.name": ["LCP", "cls", "INP", "fid"], "browser.web_vital.value": [1234.5, 0.05, "250", -1.0],
                "browser.web_vital.rating": ["good", "poor", "odd"], "browser.web_vital.navigation_type": ["navigate"],
                "browser.long_task.duration": [80.0, 120], "browser.long_task.type": ["longtask"], "browser.route_timing.duration": [300.0],
                "browser.route_timing.outcome": ["settled"], "browser.route_timing.type": ["push"], "browser.navigation_timing.load_event_end": [900.0],
                "browser.navigation_timing.dom_content_loaded_event_end": [500.0], "url.path": ["/orders/123", "/"], "session.id": self.sessions,
            }, 12, .03)
        elif event:
            record["attributes"] = self.attrs({
                "session.id": self.sessions + [self.sessions[2].upper()], "traceway.session.started_at": [started * 1000, str(started * 1000), iso(started), 5, "x"],
                "user.id": ["u1"], "url.path": ["/cart"], "exception.message": ["fallback"], "traceway.session.reason": ["r"], "plan": ["pro"],
            }, self.r.randrange(2, 7), .04)
        elif self.maybe(.7):
            record["attributes"] = self.attrs({"region": ["South"], "ms": [12], "nested": [["a", "b"]], "session.id": self.sessions, "event.name": ["x"]}, 3)
        if event:
            if self.maybe(.8):
                record["eventName"] = event
            else:
                record["attributes"].append(dict(key="event.name", value=dict(stringValue=event)))
        if self.maybe(.85):
            record["body"] = self.any() if self.maybe(.4) else dict(stringValue=self.pick("Order placed", "GET /health 200", "Payment failed", self.text()))
        if self.maybe(.5):
            record.update(traceId=self.r.choice(self.traces), spanId=self.hexid(8), flags=self.pick(0, 1, 257))
        if self.maybe(.3):
            record["severityText"] = self.pick("info", "Error", "custom")
        if self.maybe(.15):
            record["observedTimeUnixNano"] = record.pop("timeUnixNano")
        if self.maybe(.03):
            record.update(self.pick(dict(traceId="abcd"), dict(severityNumber=300), dict(spanId="0" * 16), dict(traceId="0" * 32)))
        return record

    def logs(self):
        return dict(resourceLogs=[dict(resource=self.resource(), **self.schema(), scopeLogs=[
            dict(scope=self.scope(), **self.schema(), logRecords=[self.record() for _ in range(self.r.randrange(1, 7))])
            for _ in range(self.r.randrange(1, 3))]) for _ in range(self.r.randrange(1, 3))])

    def metric(self):
        name = self.pick("system.cpu.utilization", "http.server.duration", "queue.depth", "browser.web_vital.lcp", "browser.page_view", "browser.js_error",
                         "browser.web_vital.cls", "app.start.duration", "app.frames.slow", "app.frames.slow.total", "checkout.value", "browser.unknown", "Bad Name")
        dims = lambda: self.attrs({
            "rating": ["good", "poor", "x"], "navigation_type": ["navigate"], "url.path": ["/orders/123", "/a/b"], "route": ["/orders/:id"], "state": ["idle"],
            "start_type": ["cold"], "session.id": self.sessions, "custom.plan": ["pro"], "browser.name": ["Chrome"], "cpu": [0], "release": ["1"]}, self.r.randrange(4), .05)
        exemplars = lambda: [dict(timeUnixNano=str(self.nanos()), asDouble=self.pick(3.5, 4100.0), filteredAttributes=self.attrs(
            {"session.id": self.sessions, "target": ["button#pay"], "url.path": ["/x"]}, 2, 0))] if self.maybe(.3) else []
        point = lambda **kw: dict(timeUnixNano=str(self.nanos()), attributes=dims(), **kw)
        # Requests register their metrics in parallel, so one name always has one type and unit.
        kind = len(name) % 5 if self.maybe(.4) else self.r.randrange(5)
        if not name.startswith(("browser.", "app.")):
            name += f".{kind}"
        metric = dict(name=name, unit=("", "ms", "By", "1")[len(name) % 4], description="d")
        temporality = self.pick(0, 1, 1, 2)
        if kind == 0:
            metric["gauge"] = dict(dataPoints=[point(**self.pick(dict(asDouble=1.25), dict(asInt="7"), {}, dict(asDouble=-3.0), dict(asDouble=-0.0), dict(asDouble="Infinity"))) for _ in range(3)])
        elif kind == 1:
            metric["sum"] = dict(dataPoints=[point(asInt=str(self.r.randrange(100)), exemplars=exemplars())], aggregationTemporality=temporality, isMonotonic=self.maybe(.7))
        elif kind == 2:
            counts = [self.r.randrange(5) for _ in range(4)]
            more = self.pick({}, dict(min=1.0, max=900.0), dict(min=1.0))
            metric["histogram"] = dict(aggregationTemporality=temporality, dataPoints=[
                point(count=str(sum(counts)), sum=self.r.random() * 1000, bucketCounts=[str(c) for c in counts], explicitBounds=[10, 100, 1000.5],
                      exemplars=exemplars(), **more), point(count="2", bucketCounts=[], explicitBounds=[])])
        elif kind == 3:
            counts = [self.r.randrange(4) for _ in range(6)]
            metric["exponentialHistogram"] = dict(aggregationTemporality=temporality, dataPoints=[
                point(count=str(sum(counts) + 1), sum=float(sum(counts)) * 40, scale=self.pick(3, 5, 0, -1), zeroCount="1",
                      positive=dict(offset=self.pick(0, 40, -9), bucketCounts=[str(c) for c in counts]), exemplars=exemplars(), **self.pick({}, dict(min=0.0, max=512.0)))])
        else:
            metric["summary"] = dict(dataPoints=[point(count="3", sum=9.0, quantileValues=[dict(quantile=.5, value=3.0)])])
        return metric

    def metrics(self):
        return dict(resourceMetrics=[dict(resource=self.resource(), **self.schema(), scopeMetrics=[
            dict(scope=self.scope(), metrics=[self.metric() for _ in range(self.r.randrange(1, 6))])])])

    def tags(self):
        return self.pick(None, {}, {"a": "b"}, {"zeta": "1", "alpha": "é", "session.id": self.sessions[0].upper()}, {"userId": "5", "url": "/x"})

    def at(self):
        return self.pick(iso(self.nanos() / 1e9), iso(self.nanos() // 10**9), iso(self.nanos() // 10**9).replace("Z", "+02:00"))

    def run(self):
        run = dict(id=self.pick(self.uuid(), self.uuid(), "not-a-uuid", ""), endpoint=self.pick("GET /api/users", "GET /health", "send-mail", ""),
                   duration=self.r.randrange(10**9), statusCode=self.pick(200, 404, 500), recordedAt=self.at(), isTask=self.maybe(.3),
                   attributes=self.tags(), bodySize=self.r.randrange(1000), clientIP=self.pick("", "203.0.113.9"), isStream=self.maybe(.1))
        if self.maybe(.6):
            ids = [self.uuid() for _ in range(3)]
            run["spans"] = [dict(id=self.pick(i, i, i, "bad"), name=self.text(), startTime=self.at(), duration=self.r.randrange(10**8),
                                 parentSpanId=self.pick("", ids[0], "bad", None), attributes=self.tags()) for i in ids]
        if self.maybe(.2):
            run["distributedTraceId"] = self.uuid()
        return run

    def segment(self):
        started = self.now - self.r.randrange(900, 7200)
        # Parallel uploads of one segment overwrite each other in any order.
        self.segments += 1
        return dict(sessionId=self.pick(*self.sessions, "", None), exceptionId=self.pick(self.uuid(), "", "x"), segmentIndex=self.segments,
                    startedAt=self.pick(iso(started), None), endedAt=self.pick(iso(started + 30), None),
                    events=self.pick([], [dict(type=4, timestamp=started * 1000, data=dict(href="<x>", n=1.50))], None),
                    logs=self.pick(None, [dict(level="error", message="boom " + self.stack(), timestamp=iso(started))]),
                    actions=self.pick(None, [dict(type="click", selector="a")]))

    def session(self):
        started = self.now - self.r.randrange(4000, 9000)
        return dict(id=self.pick(*self.sessions, "bad"), startedAt=iso(started), endedAt=self.pick(None, iso(started + 600), iso(started - 5)),
                    attributes=self.tags(), clientIP=self.pick("", "192.0.2.1"), traceId=self.pick(None, self.uuid()))

    def report(self):
        frame = lambda: dict(
            traces=[self.run() for _ in range(self.r.randrange(4))],
            stackTraces=[dict(stackTrace=self.stack(), recordedAt=self.at(), attributes=self.tags(), isMessage=self.maybe(.2), isTask=self.maybe(.2),
                              traceId=self.pick(None, self.uuid(), "bad"), sessionId=self.pick(None, *self.sessions), id=self.pick(None, self.uuid()),
                              sessionRecordingId=self.pick(None, self.uuid())) for _ in range(self.r.randrange(3))],
            metrics=[dict(name=self.pick("cpu.used_pcnt", "mem.used", "custom", ""), value=self.r.random() * 100, recordedAt=self.at(), tags=self.tags())
                     for _ in range(self.r.randrange(4))],
            sessions=[self.session() for _ in range(self.r.randrange(3))],
            sessionRecordings=[self.segment() for _ in range(self.r.randrange(2))])
        return dict(appVersion=self.pick("", "1.2.3"), serverName=self.pick("", "host-1"), collectionFrames=[frame() for _ in range(self.r.randrange(1, 3))])

    def recordings(self):
        return dict(debugIds=self.pick(None, {"app.js": "85314830-023f-4cf1-a267-535f4e37bb17"}), segments=[self.segment() for _ in range(self.r.randrange(1, 4))])

    def requests(self, rounds, projects):
        for _ in range(rounds):
            for signal, build in [("traces", self.spans), ("logs", self.logs), ("metrics", self.metrics)]:
                message = build()
                proto = self.maybe()
                body = encode(REQUESTS[signal], message) if proto else json.dumps(message, ensure_ascii=self.maybe()).encode()
                headers = {"Content-Type": "application/x-protobuf" if proto else "application/json"}
                yield self.r.choice(projects), "otel/v1/" + signal, self.packed(body, headers), headers
            for route, build in [("report", self.report), ("recordings", self.recordings)]:
                headers = {"Content-Type": "application/json"}
                yield self.r.choice(projects), route, self.packed(json.dumps(build()).encode(), headers), headers

    def packed(self, body, headers):
        headers["X-Forwarded-For"] = "203.0.113.%d" % self.r.randrange(1, 250)
        if self.maybe():
            headers["Content-Encoding"] = "gzip"
            return gzip.compress(body, mtime=0)
        return body


def iso(t):
    text = datetime.fromtimestamp(t, timezone.utc).isoformat()
    return text.replace("+00:00", "Z")


# ---- servers

def free_port():
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def call(connection, method, path, body=None, token=None, headers=None):
    headers = {"Content-Type": "application/json", **(headers or {})}
    if token:
        headers["Authorization"] = "Bearer " + token
    connection.request(method, "/api/" + path, body if isinstance(body, bytes) or body is None else json.dumps(body).encode(), headers)
    response = connection.getresponse()
    return response.status, response.read()


@contextmanager
def server(binary, directory):
    port = free_port()
    env = dict(PATH=os.environ["PATH"], HOME=str(directory), PORTS=str(port), JWT_SECRET=SECRET, APP_BASE_URL=f"http://127.0.0.1:{port}",
               SQLITE_PATH=str(directory / "traceway.db"), STORAGE_PATH=str(directory / "storage"), SQLITE_RETENTION_DAYS="0",
               TRUSTED_PROXIES="127.0.0.1")
    env |= {name: os.environ[name] for name in ("JAVA_HOME", "DUCKDB_MEMORY_LIMIT") if name in os.environ}
    with open(directory / "server.log", "ab") as log:
        process = subprocess.Popen([str(Path(binary).resolve())], env=env, cwd=directory, stdout=log, stderr=subprocess.STDOUT)
    connection = HTTPConnection("127.0.0.1", port, timeout=60)
    try:
        for _ in range(600):
            if process.poll() is not None:
                raise SystemExit("server stopped: " + (directory / "server.log").read_text()[-2000:])
            try:
                if call(connection, "GET", "has-organizations")[0] == 200:
                    break
            except OSError:
                connection.close()
                time.sleep(.05)
        yield connection
    finally:
        connection.close()
        process.terminate()
        try:
            process.wait(60)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait()


def register(connection):
    status, body = call(connection, "POST", "register", dict(email="owner@example.com", password="testing-123", name="Owner",
                        organizationName="Labs", timezone="UTC", projectName=FRAMEWORKS[0], framework=FRAMEWORKS[0]))
    assert status == 201, body
    bundle = json.loads(body)
    projects = [bundle["project"]]
    for framework in FRAMEWORKS[1:]:
        status, body = call(connection, "POST", "projects?projectId=" + projects[0]["id"], dict(name=framework, framework=framework), bundle["token"])
        assert status == 201, body
        projects.append(json.loads(body))
    status, body = call(connection, "PUT", "projects?projectId=" + projects[-1]["id"], SETTINGS, bundle["token"])
    assert status == 200, body
    return [project["token"] for project in projects]


# ---- what they stored

def duckdb(path, sql):
    """Rows of a DuckDB file nobody has open, through the duckdb command."""
    env = {k: v for k, v in os.environ.items() if k != "AI_AGENT"}
    out = subprocess.run(["duckdb", "-json", str(path), sql], env=env, check=True, capture_output=True, text=True).stdout
    return json.loads(out) if out.strip() else []


class Stored:
    def __init__(self, directory, started, ended):
        self.directory = directory
        self.window = (started - 60, ended + 60)
        self.tables = {}
        self.columns = {}
        if (directory / "traceway_telemetry.duckdb").exists():
            self._read_duckdb(directory / "traceway_telemetry.duckdb")
        else:
            self._read(directory / "traceway_telemetry.db", None)
        self._read(directory / "traceway.db", {"metric_registry"})
        self.files = {}
        root = directory / "storage"
        for path in root.rglob("*") if root.exists() else []:
            if path.is_file():
                raw = path.read_bytes()
                self.files.setdefault(str(path.relative_to(root)), gzip.decompress(raw) if raw[:2] == b"\x1f\x8b" else raw)

    def _read(self, path, only):
        db = sqlite3.connect(f"file:{path}?mode=ro", uri=True)
        # Go stores text that is not UTF-8 as it came; both servers show it with replacement characters.
        db.text_factory = lambda raw: re.sub("[\udc80-\udcff]", "\ufffd", raw.decode(errors="surrogateescape"))
        for (name,) in db.execute("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' ORDER BY name").fetchall():
            if (only is None or name in only) and "migration" not in name:
                rows = db.execute(f'SELECT * FROM "{name}"')
                self.columns[name] = [c[0] for c in rows.description]
                self.tables[name] = rows.fetchall()
        db.close()

    def _read_duckdb(self, path):
        columns = {}
        for column in duckdb(path, "SELECT table_name, column_name, data_type FROM duckdb_columns() WHERE NOT internal ORDER BY table_name, column_index"):
            if "migration" not in column["table_name"]:
                columns.setdefault(column["table_name"], []).append((column["column_name"], column["data_type"]))
        for name, found in columns.items():
            read = ", ".join(f'hex("{c}") AS "{c}"' if kind == "BLOB" else f'"{c}"' for c, kind in found)
            blobs = {c for c, kind in found if kind == "BLOB"}
            self.columns[name] = [c for c, _ in found]
            self.tables[name] = [tuple(bytes.fromhex(v) if c in blobs and v is not None else v for c, v in row.items())
                                 for row in duckdb(path, f'SELECT {read} FROM "{name}"')]

    def ids(self):
        found = set()
        for rows in self.tables.values():
            for row in rows:
                for value in row:
                    if isinstance(value, str):
                        found.update(m.group() for m in UUID.finditer(value))
        for name in self.files:
            found.update(m.group() for m in UUID.finditer(name))
        return found

    def normal(self, value, shared, row=()):
        """The value with what only this server can know replaced by its form."""
        if isinstance(value, bytes):
            own = {m.group() for text in row if isinstance(text, str) for m in UUID.finditer(text)} - shared
            for found in own:
                plain = found.replace("-", "")
                value = value.replace(bytes.fromhex(plain), b"u" * 16).replace(plain.encode(), b"u" * 32).replace(found.encode(), b"u" * 36)
            if own and b"traceway.native.span_id" in value:
                # The 8 byte ids of a native span are derived from the ones above.
                value = re.sub(rb"(\n\x10.{16}\x12\x08).{8}(?:(\x22\x08).{8})?", rb"\1uuuuuuuu\2", value, count=1, flags=re.S)
            return hashlib.sha256(value).hexdigest()[:16], len(value)
        if isinstance(value, float):
            return struct.pack(">d", value).hex(), value
        if not isinstance(value, str):
            return value
        value = UUID.sub(lambda m: m.group() if m.group() in shared or m.group(1) != "4" else re.sub("[0-9a-f]", "u", m.group()), value)
        return TIME.sub(self._time, value)

    def _time(self, match):
        text = match.group()
        plain = re.sub(r" UTC$|Z$|[+-]\d\d:?\d\d$", "", text).replace("T", " ")[:19]
        at = datetime.strptime(plain, "%Y-%m-%d %H:%M:%S").replace(tzinfo=timezone.utc).timestamp() if plain[:4] > "1900" else 0
        if not self.window[0] <= at <= self.window[1]:
            return text
        return re.sub(r"\d", "9", re.sub(r"\.\d+", ".9", text))


def merged(cells):
    """One row per minute and series: a flush in the middle of one leaves two rows, which readers add up."""
    out = {}
    for cell in cells:
        key = tuple(cell[c] for c in ("project_id", "name", "recorded_at", "grain_seconds", "dims"))
        buckets = json.loads(cell["buckets"])
        into = out.setdefault(key, {**cell, "cnt": 0, "total": 0, "zero_cnt": 0, "weight_squares": 0, "buckets": {}})
        for column in ("cnt", "total", "zero_cnt", "weight_squares"):
            into[column] = float(f"{into[column] + cell[column]:.12g}")
        into["min_val"], into["max_val"] = min(into["min_val"], cell["min_val"]), max(into["max_val"], cell["max_val"])
        for index, count in buckets.items():
            into["buckets"][index] = into["buckets"].get(index, 0) + count
    return [{**cell, "buckets": json.dumps(cell["buckets"], sort_keys=True)} for cell in out.values()]


def compare(go, java, show):
    shared = go.ids() & java.ids()
    differences = 0
    for name in sorted(go.tables.keys() | java.tables.keys()):
        ours = {}
        for side, stored in (("go", go), ("java", java)):
            columns = stored.columns.get(name, [])
            skipped = {"id"} if name == "metric_registry" else set()
            found = stored.tables.get(name, [])
            if name == "metric_histograms":
                found = [tuple(cell[c] for c in columns) for cell in merged(dict(zip(columns, row)) for row in found)]
            ours[side] = [{c: stored.normal(v, shared, row) for c, v in zip(columns, row) if c not in skipped} for row in found]
        rows = {side: Counter(json.dumps(row, sort_keys=True) for row in found) for side, found in ours.items()}
        only_go, only_java = (rows["go"] - rows["java"]), (rows["java"] - rows["go"])
        same = sum((rows["go"] & rows["java"]).values())
        print(f"{name:28} go {len(ours['go']):6} java {len(ours['java']):6} same {same:6}")
        differences += max(sum(only_go.values()), sum(only_java.values()))
        report(only_go, only_java, show)
    mine = [{stored.normal(k, shared): v for k, v in stored.files.items()} for stored in (go, java)]
    names = sorted(mine[0].keys() | mine[1].keys())
    different = [n for n in names if mine[0].get(n) != mine[1].get(n)]
    print(f"{'files':28} go {len(go.files):6} java {len(java.files):6} same {len(names) - len(different):6}")
    for name in different[:show]:
        print("  ", name, "\n    go  ", str(mine[0].get(name))[:600], "\n    java", str(mine[1].get(name))[:600])
    return differences + len(different)


def report(only_go, only_java, show):
    """Prints unmatched rows next to the row of the other side they agree with most."""
    left = [json.loads(r) for r in only_go.elements()]
    right = [json.loads(r) for r in only_java.elements()]
    fields = Counter()
    shown = 0
    for row in left:
        best = max(right, key=lambda other: sum(row[c] == other.get(c) for c in row), default=None)
        if best is not None:
            right.remove(best)
        off = [c for c in row if best is None or row[c] != best.get(c)]
        fields.update([", ".join(off)] if best is not None else ["(missing in java)"])
        if shown < show:
            shown += 1
            for c in off if best is not None else list(row)[:8]:
                print(f"   {c}\n      go   {str(row[c])[:500]!r}\n      java {str(best.get(c) if best else None)[:500]!r}")
    if right:
        fields["(only in java)"] += len(right)
        print("   only in java:", str(right[0])[:600])
    for names, count in fields.most_common(8):
        print(f"   {count} x {names}")


def answer(response):
    status, body = response
    try:
        return status, json.loads(body.replace("\u00a0".encode(), b" "))
    except ValueError:
        return status, body


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("go")
    parser.add_argument("java", nargs="?", default=str(Path(__file__).resolve().parent.parent / "bin/traceway-java"))
    parser.add_argument("--seed", type=int, default=1)
    parser.add_argument("--rounds", type=int, default=60)
    parser.add_argument("--keep", help="keep both servers' directories here")
    parser.add_argument("--show", type=int, default=3)
    options = parser.parse_args()
    with tempfile.TemporaryDirectory() as temporary:
        root = Path(options.keep or temporary)
        shutil.rmtree(root / "go", ignore_errors=True)
        shutil.rmtree(root / "java", ignore_errors=True)
        (root / "go").mkdir(parents=True)
        with server(options.go, root / "go") as connection:
            tokens = register(connection)
        shutil.copytree(root / "go", root / "java")
        requests = list(Payloads(options.seed, int(time.time())).requests(options.rounds, tokens))
        answers, stored = [], []
        for name, binary in (("go", options.go), ("java", options.java)):
            started = time.time()
            with server(binary, root / name) as connection:
                answers.append([answer(call(connection, "POST", path, body, token, headers)) for token, path, body, headers in requests])
                # Client metrics are registered with the flush after the last request.
                time.sleep(6)
            stored.append(Stored(root / name, started, time.time()))
        different = [(r, g, j) for r, g, j in zip(requests, *answers) if g != j]
        print(f"{'responses':28} {len(requests)} sent, {len(different)} differ, statuses {dict(Counter(a[0] for a in answers[0]))}")
        for request, go, java in different[:options.show]:
            print("  ", request[1], "\n    go  ", str(go)[:300], "\n    java", str(java)[:300])
        total = len(different) + compare(*stored, options.show)
    print("no differences" if total == 0 else f"{total} differences")
    raise SystemExit(total != 0)


if __name__ == "__main__":
    main()
