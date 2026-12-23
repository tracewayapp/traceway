#!/usr/bin/env python3
"""Compares the telemetry reads of two servers field by field.

The reference server ingests a data set and stops. Each server then opens its own copy of the database files and answers
the same requests; every difference in status, JSON type, value, null-vs-empty or field order is printed.

    REFERENCE=/path/to/traceway-go SERVER=backend-java/bin/traceway-java python3 backend-java/tools/compare_reads.py
"""
import gzip
import json
import os
from pathlib import Path
import random
import re
import secrets
import shutil
import sys
import tempfile
import time
from urllib.parse import quote
from uuid import UUID

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "backend-rust" / "tests"))
from server import iso, serve  # noqa: E402

NOW = int(time.time())
AT = NOW - 3600
RANDOM = random.Random(7)
RANGE = dict(fromDate=iso(AT - 1800), toDate=iso(NOW + 60))
# Times of the answer itself.
CLOCK = {"lastUpdated", "refreshedAt"}


def attributes(values):
    return [dict(key=k, value=dict(stringValue=v) if isinstance(v, str) else dict(intValue=str(v)) if isinstance(v, int)
                 else dict(doubleValue=v)) for k, v in values.items()]


def hexid(n, width):
    return format(n, "x").rjust(width, "a")


def span(trace, n, parent, name, start, ms, kind=1, status=0, events=(), **attrs):
    begin = int(start * 1e9)
    row = dict(traceId=hexid(trace, 32), spanId=hexid(trace * 100 + n, 16), name=name, kind=kind, startTimeUnixNano=str(begin),
               endTimeUnixNano=str(begin + int(ms * 1e6)), status=dict(code=status),
               attributes=attributes({k.replace("__", "."): v for k, v in attrs.items()}), events=list(events))
    if parent is not None:
        row["parentSpanId"] = hexid(trace * 100 + parent, 16)
    return row


def spans(service, rows, **resource):
    return dict(resource=dict(attributes=attributes({"service.name": service, **resource})),
                scopeSpans=[dict(scope=dict(name="lib"), spans=rows)])


def thrown(at, text):
    return dict(name="exception", timeUnixNano=str(int(at * 1e9)), attributes=attributes({
        "exception.type": "ValueError", "exception.message": text,
        "exception.stacktrace": f"ValueError: {text}\n  at run (/srv/app/{text.split()[0]}.py:12)"}))


def traces():
    first, second = [], []
    routes = ["GET /orders", "POST /orders", "GET /orders/:id", "GET /health", "DELETE /carts/:id"]
    for t in range(1, 41):
        at = AT + t * 60 + RANDOM.random()
        method, route = RANDOM.choice(routes).split(" ")
        code = RANDOM.choice([200, 200, 200, 201, 404, 500, 503])
        length = RANDOM.choice([3, 20, 90, 450, 2100]) + RANDOM.random()
        fault = [thrown(at + .001, f"case {t % 4}")] if code >= 500 else []
        first.append(span(t, 1, None, f"{method} {route}", at, length, 2, 2 if code >= 500 else 0, fault, http__route=route,
                          http__request__method=method, http__response__status_code=code, tenant=f"t{t % 3}", items=t))
        for n in range(2, 2 + t % 5):
            first.append(span(t, n, n - 1 if t % 2 else 1, f"SELECT table{n}", at + n / 1000, length / 4, 3,
                              db__system__name="postgresql", db__query__text=f"SELECT * FROM table{n} WHERE a = 1", rows=n * t))
        if t % 5 == 0:
            second.append(span(t, 50, 1, "charge", at + .002, length / 2, 5, 0, [thrown(at + .003, "card declined")],
                               messaging__system="kafka"))
            second.append(span(t, 51, 50, "work", at + .003, length / 3))
    for t in range(50, 62):
        at = AT + t * 30
        first.append(span(t, 1, None, RANDOM.choice(["nightly", "cleanup"]), at, 100 + t, 5, t % 3 and 0 or 2,
                          [thrown(at, "task broke")] if t % 3 == 0 else [], messaging__system="kafka", job=t))
        first.append(span(t, 2, 1, "step", at, 40))
    for t in range(70, 90):
        at = AT + t * 25
        answer = dict(choices=[dict(message=dict(role="assistant", content="damn fine" if t % 4 == 0 else "ok", tool_calls=[dict(
            id="1", type="function", function=dict(name=["search", "fetch"][t % 2], arguments="{}"))] if t % 3 == 0 else []),
            finish_reason="stop")])
        first.append(span(t, 1, None, ["chat", "summarize"][t % 2], at, 500 + t * 7, 3, 0, [], openinference__span__kind="LLM",
                          gen_ai__request__model=["gpt-x", "claude-y"][t % 2], gen_ai__system="openai", gen_ai__operation__name="chat",
                          gen_ai__usage__input_tokens=100 + t, gen_ai__usage__output_tokens=20 + t,
                          gen_ai__conversation__id=f"talk-{t % 6}", user__id=f"user-{t % 4}",
                          **{"input.value": json.dumps([dict(role="user", content=f"hello {t}")]), "output.value": json.dumps(answer)}))
    return (dict(resourceSpans=[spans("shop", first, **{"host.name": "h1"})]),
            dict(resourceSpans=[spans("billing", second)]))


def log_records():
    rows = []
    for i in range(300):
        at = AT + i * 9 + RANDOM.random()
        severity = RANDOM.choice([0, 1, 5, 9, 9, 13, 17, 21])
        row = dict(timeUnixNano=str(int(at * 1e9)), severityNumber=severity, severityText=["", "WARN", "Info"][i % 3],
                   body=dict(stringValue=f"order {i % 17} 100% done_ok"), attributes=attributes(dict(
                       region=["north", "south"][i % 2], ms=RANDOM.choice([1, 5, 250, 1.5, 9999.25]), code=i, **{"a.b": "x"})))
        if i % 4 == 0:
            row |= dict(traceId=hexid(i % 40 + 1, 32), spanId=hexid((i % 40 + 1) * 100 + 1, 16))
        rows.append(row)
    return dict(resourceLogs=[dict(resource=dict(attributes=attributes({"service.name": name, "zone": name})), scopeLogs=[
        dict(scope=dict(name="app", version="1"), logRecords=part)]) for name, part in (("shop", rows[::2]), ("billing", rows[1::2]))])


SESSIONS = [str(UUID(int=0xabc0000 + n)) for n in range(8)]


def browser_logs():
    rows = []

    def event(name, sid, at, body="", severity=9, **attrs):
        values = {"session.id": sid, "traceway.session.started_at": str(int(start * 1000)),
                  **{k.replace("__", "."): v for k, v in attrs.items()}}
        rows.append(dict(eventName=name, timeUnixNano=str(int(at * 1000) * 10**6), severityNumber=severity,
                         body=dict(stringValue=body), attributes=attributes(values)))
    for n, sid in enumerate(SESSIONS):
        start = AT + n * 200
        event("session.start", sid, start, customer=f"c{n % 3}")
        paths = ["/", "/shop", "/cart", "/pay"][:n % 4 + 1]
        for i, path in enumerate(paths):
            event("page_view", sid, start + 5 + i * 10, route=path, plan="pro" if n % 2 else "free")
            event("browser.navigation", sid, start + 5 + i * 10, url__full="https://a.test" + path, navigation__from="/before",
                  **({"browser.navigation.same_document": "true"} if i else {}))
        event("browser.console", sid, start + 12, f"line {n}", [0, 5, 13, 17][n % 4])
        event("browser.user_action.click", sid, start + 14, browser__css_selector="#pay", app__widget__text="Pay now")
        event("traceway.action", sid, start + 15, traceway__action__name="buy", traceway__action__category="shop",
              traceway__action__data='{"total": 12.50, "big": 12345678901234567890, "nested": {"b": 1, "a": [1, null]}}')
        event("custom.thing", sid, start + 16, **{f"field{i}": str(i) for i in range(25)})
        event("exception", sid, start + 17, exception__type="TypeError", exception__message=f"x{n % 2} is undefined",
              exception__stacktrace=f"TypeError: x is undefined\n    at f (https://a.test/app{n % 2}.js:1:{n % 2 + 10})")
        if n % 2:
            event("session.end", sid, start + 60 + n)
    return dict(resourceLogs=[dict(resource=dict(attributes=attributes({"service.name": "web", "browser.name": "Firefox"})),
                                   scopeLogs=[dict(logRecords=rows)])])


def browser_spans():
    rows = [span(100 + n, i, None, "GET", AT + n * 200 + 20 + i, 30 * i, 3, i % 3, session__id=sid, http__request__method="GET",
                 url__full=f"https://api.test/{i}", **({"http.response.status_code": 200 + i} if i % 2 else {}))
            for n, sid in enumerate(SESSIONS) for i in range(1, 5)]
    return dict(resourceSpans=[spans("web", rows)])


def recordings():
    segments = [dict(sessionId=sid, segmentIndex=i, startedAt=iso(AT + n * 200 + i * 20), endedAt=iso(AT + n * 200 + i * 20 + 20),
                     events=[dict(type=3, timestamp=(AT + n * 200 + i) * 1000, data=dict(source=i, html="<b>&</b>")),
                             dict(type="flutter_video", url="clip")], logs=[dict(type="log", message=f"m{i}")] if i % 2 else [])
                for n, sid in enumerate(SESSIONS[:5]) for i in range(3)]
    return dict(segments=segments)


def metrics():
    def gauge(name, rows):
        return dict(name=name, gauge=dict(dataPoints=[dict(timeUnixNano=str(int(t * 1e9)), asDouble=v, attributes=attributes(a))
                                                      for t, v, a in rows]))
    hosts = []
    for i, h in enumerate(("web-1", "web-2")):
        # Not both at once: the reference orders servers that reported at the same time at random.
        times = [NOW - 60 * m - i for m in range(1, 25)]
        rows = [
            gauge("system.cpu.utilization", [(t, v, dict(state=s, cpu="0")) for t in times for s, v in (("idle", .7), ("user", .2))]),
            gauge("system.memory.utilization", [(t, .4 + t % 7 / 100, dict(state="used")) for t in times]),
            gauge("system.filesystem.utilization", [(t, v, dict(mode=m, mountpoint=p)) for t in times
                                                    for m, p, v in (("rw", "/", .5), ("ro", "/snap", 1.0)) if h == "web-1" or m == "ro"]),
            gauge("system.network.io", [(t, (t - NOW + 9000) * f, dict(direction=d, device=v)) for t in times
                                        for d, f in (("receive", 10), ("transmit", 3)) for v in ("eth0", "eth1")])]
        hosts.append(dict(resource=dict(attributes=attributes({"service.name": h, "host.name": h, "os.type": "linux",
                                                               "k8s.cluster.name": "main"})), scopeMetrics=[dict(metrics=rows)]))
    return dict(resourceMetrics=hosts)


def native():
    rows = [dict(name=name, value=value * (1 + i % 5 / 10), recordedAt=iso(NOW - 90 * i), tags={})
            for i in range(1, 80) for name, value in (("cpu.used_pcnt", 41.3), ("mem.used", 512), ("mem.total", 2048),
                                                      ("go.go_routines", 77), ("go.gc_pause", 3.7e6), ("go.num_gc", 12))]
    messages = [dict(stackTrace=f"note {i % 2}", recordedAt=iso(AT + i), isMessage=True, attributes={"k": "v"}) for i in range(5)]
    return dict(serverName="sdk-1", appVersion="v2", collectionFrames=[dict(metrics=rows, stackTraces=messages)])


def seed(c, other, web):
    main, foreign = traces()
    c.call("POST", "otel/v1/traces", main, token=c.ingest)
    c.call("POST", "otel/v1/traces", foreign, token=other["token"])
    c.call("POST", "otel/v1/logs", log_records(), token=c.ingest)
    c.call("POST", "otel/v1/metrics", metrics(), token=c.ingest)
    c.call("POST", "report", native(), token=c.ingest)
    c.call("POST", "otel/v1/logs", browser_logs(), token=web["token"])
    c.call("POST", "otel/v1/traces", browser_spans(), token=web["token"])
    c.call("POST", "recordings", recordings(), token=web["token"])
    time.sleep(6)


def requests(project, web, org):
    """(method, path, body) of every read, over the sorts, searches and pages that take their own path."""
    def page(number=1, size=10):
        return dict(pagination=dict(page=number, pageSize=size))
    orders = [dict(), dict(orderBy="count", sortDirection="asc"), dict(orderBy="p50_duration"), dict(orderBy="p95_duration"),
              dict(orderBy="avg_duration"), dict(orderBy="last_seen", sortDirection="asc"), dict(orderBy="impact"),
              dict(orderBy="total_cost"), dict(orderBy="total_tokens"), dict(orderBy="error_rate"), dict(orderBy="nonsense")]

    def lists(path, extra=({},), at=project):
        for more in extra:
            for order in orders:
                for number, size in ((1, 10), (2, 3), (9, 10)):
                    yield "POST", f"{path}{'&' if '?' in path else '?'}projectId={at}", {**RANGE, **page(number, size), **order, **more}
    named = [{}, dict(search="ORD"), dict(search="zzz"), dict(rootFilter="root"), dict(rootFilter="non-root")]
    yield from lists("endpoints/grouped", named + [dict(methodFilter="post")])
    yield from lists("endpoints")
    yield from lists("tasks/grouped", named)
    yield from lists("tasks")
    yield from lists("ai-traces/grouped", named)
    yield from lists("ai-conversations/grouped", [{}, dict(search="talk"), dict(userId="user-1"), dict(model="gpt-x"),
                                                  dict(toolName="search"), dict(flaggedOnly=True)])
    yield from lists("ai-users/grouped", [{}, dict(search="user-1")])
    for name in ("GET /orders", "POST /orders", "GET /none"):
        filters = [{}, dict(attributeFilters=[dict(key="tenant", value="t1")]),
                   dict(attributeFilters=[dict(key="tenant", value="t", contains=True, exclude=True)]), dict(search="t2")]
        yield from lists("endpoints/endpoint?endpoint=" + quote(name, safe=""), filters)
        yield "GET", f"endpoints/slow?projectId={project}&endpoint={quote(name)}", None
    for name in ("nightly", "none"):
        yield from lists("tasks/task?task=" + name)
    yield from lists("ai-traces/trace?traceName=chat")
    for n in range(7):
        yield "POST", f"ai-conversations/conversation?projectId={project}", dict(conversationId=f"talk-{n}")
        yield "POST", f"ai-conversations/conversation?projectId={project}", dict(conversationId=f"talk-{n}", **RANGE)
    for metric in ("total_time", "p50", "p95", "p99", "bad"):
        yield "POST", f"endpoints/chart?projectId={project}", dict(RANGE, metricType=metric, intervalMinutes=10)
    for at in (project, web):
        yield "GET", f"dashboard?projectId={at}", None
        yield "GET", f"dashboard?projectId={at}&servers=sdk-1&fromDate={iso(AT)}&toDate={iso(NOW)}", None
        yield "GET", f"dashboard/overview?projectId={at}", None
        yield "POST", f"stats?projectId={at}", {}
        for order in ("last_seen", "first_seen", "count", "last_seen_asc", "count_asc"):
            for more in ({}, dict(search="case"), dict(searchType="issues"), dict(searchType="messages"), dict(includeArchived=True)):
                yield "POST", f"exception-stack-traces?projectId={at}", {**RANGE, **page(1, 5), "orderBy": order, **more}
    logs = [{}, dict(search="100%"), dict(search="done_ok"), dict(search="shop", searchType="service"), dict(minSeverity=13),
            dict(serviceName="shop"), dict(traceId=hexid(5, 32)), dict(traceId=hexid(5, 32), wholeTrace=True),
            dict(spanId=hexid(501, 16)), dict(scopeName="app"), dict(body="order 3")]
    for scope, key, value in (("log", "region", "north"), ("resource", "zone", "shop"), ("log", "code", "12"), ("log", "none", "")):
        for flags in ({}, dict(exclude=True), dict(contains=True), dict(exists=True), dict(exists=True, exclude=True),
                      dict(contains=True, exclude=True)):
            logs.append(dict(attributeFilters=[dict(scope=scope, key=key, value=value, **flags)]))
    for more in logs:
        for order in ({}, dict(orderBy="severity_number", sortDirection="asc"), dict(orderBy="service_name")):
            yield "POST", f"logs?projectId={project}", {**RANGE, **page(1, 7), **order, **more}
        yield "POST", f"logs/histogram?projectId={project}", dict(RANGE, **more)
        for key in ("ms", "code", "region"):
            chart = dict(RANGE, attribute=dict(scope="log", key=key), **more)
            yield "POST", f"logs/attribute-series?projectId={project}", dict(chart, maxBuckets=20)
            yield "POST", f"logs/attribute-distribution?projectId={project}", dict(chart, bins=RANDOM.choice([0, 7, 60]))
    found = [{}, dict(name="SELECT"), dict(serviceName="shop"), dict(kind=3), dict(status=2), dict(minDurationMs=50),
             dict(maxDurationMs=30.5), dict(traceId=hexid(4, 32))]
    for flags in ({}, dict(exclude=True), dict(contains=True), dict(exists=True), dict(exists=True, exclude=True)):
        found.append(dict(attributeFilters=[dict(key="tenant", value="t1", **flags)]))
    for more in found:
        for order in ("", "start_time asc", "duration desc", "duration asc", "junk"):
            yield "POST", f"spans/search?projectId={project}", {**RANGE, **page(1, 9), "orderBy": order, **more}
        for attribute in ("", "rows", "tenant"):
            yield "POST", f"spans/series?projectId={project}", dict(RANGE, attribute=attribute, maxBuckets=15, **more)
            yield "POST", f"spans/distribution?projectId={project}", dict(RANGE, attribute=attribute, **more)
    for t in (4, 5, 10, 51, 72, 999):
        at = quote(iso(AT + 600))
        yield "GET", f"spans/traces/{hexid(t, 32)}?projectId={project}&at={at}", None
        yield "GET", f"spans/traces/{hexid(t, 32)}/spans/{hexid(t * 100 + 1, 16)}/attributes?projectId={project}&at={at}", None
        yield "GET", f"otel/spans/{hexid(t, 32)}/{hexid(t * 100 + 1, 16)}?projectId={project}&at={at}", None
        yield "POST", f"distributed-traces/{hexid(t, 32)}", dict(recordedAt=iso(AT + 600))
        yield "POST", f"distributed-traces/{hexid(t, 32)}", None
    for more in ({}, dict(search="c1"), dict(search=SESSIONS[1]), dict(attributeFilters=[dict(key="customer", value="c1")]),
                 dict(attributeFilters=[dict(key="customer", value="c1", exclude=True)]), dict(triggerId="x"), dict(ruleId=5)):
        for order in ({}, dict(orderBy="duration"), dict(orderBy="duration", sortDirection="asc"), dict(orderBy="started_at", sortDirection="asc")):
            yield "POST", f"sessions?projectId={web}", {**RANGE, **page(1, 5), **order, **more}
    yield "GET", f"sessions/recording-reasons?projectId={web}", None
    for n, sid in enumerate(SESSIONS):
        yield "POST", f"sessions/{sid}?projectId={web}", {}
        yield "GET", f"sessions/{sid}/recording?projectId={web}&startedAt={quote(iso(AT + n * 200))}", None
        for anchor in ("start", "end"):
            yield "GET", f"sessions/{sid}/timeline?projectId={web}&from={quote(iso(AT))}&to={quote(iso(NOW))}&anchor={anchor}", None
    spell = f"projectId={web}&from={quote(iso(AT - 60))}&to={quote(iso(NOW))}"
    for more in ("", "&depth=10", "&depth=all", "&event=page_view", "&suggest=keys", "&suggest=values&key=plan", "&suggest=values&key=plan&search=PR",
                 "&filter=" + quote('{"key":"plan","value":"pro"}'), "&filter=" + quote('{"key":"plan","value":"pro","exclude":true}'),
                 "&filter=" + quote('{"key":"customer","value":"c","contains":true}'), "&filter=x", "&depth=3", "&suggest=no"):
        yield "GET", f"visitor-paths?{spell}{more}", None
    yield "GET", f"organizations/{org}/overview/servers", None
    yield "GET", f"organizations/{org}/overview/counts", None
    yield "GET", f"organizations/{org}/overview/monitors", None
    for order in ("", "count", "count_asc", "first_seen_asc", "last_seen"):
        for number in (1, 2, 200):
            yield "POST", f"organizations/{org}/overview/issues", {**RANGE, **page(number, 6), "orderBy": order}
    yield "POST", f"organizations/{org}/overview/pages", page()
    yield "POST", f"organizations/{org}/overview/incidents", page()
    # What Go refuses.
    for path in ("endpoints", "endpoints/grouped", "tasks", "logs", "spans/search", "sessions", "exception-stack-traces",
                 "ai-traces/grouped", "logs/attribute-series", "spans/series"):
        for body in ({}, {**RANGE, **page(0, 5)}, {**RANGE, **page(1, 5000)}, page(), dict(fromDate="x"), dict(distributedTraceId="a"),
                     {**page(), "fromDate": iso(AT - 90 * 86400), "toDate": iso(NOW), "search": "x"}, {**page(), "fromDate": iso(NOW), "toDate": iso(AT)}):
            yield "POST", f"{path}?projectId={project}", body


def followups(answers):
    """Detail pages of what the lists answered."""
    for path, answer in answers:
        if not isinstance(answer, dict) or not isinstance(answer.get("data"), list):
            continue
        project = re.search("projectId=([^&]+)", path)
        for row in answer["data"][:4] if project else ():
            at = f"?projectId={project[1]}"
            if re.match(r"(endpoints|tasks)(\?|/task|/endpoint)", path):
                body = dict(recordedAt=row["recordedAt"])
                yield "POST", f"{path.split('?')[0].split('/')[0]}/{row['id']}{at}", body
                yield "POST", f"{path.split('?')[0].split('/')[0]}/{row['id']}{at}", None
            elif path.startswith("ai-traces/trace"):
                yield "POST", f"ai-traces/{row['id']}{at}", dict(recordedAt=row["recordedAt"])
            elif path.startswith("exception-stack-traces?"):
                yield "POST", f"exception-stack-traces/{row['exceptionHash']}{at}", dict(pagination=dict(page=1, pageSize=3))
            elif path.startswith("exception-stack-traces/"):
                yield "POST", f"exception-stack-traces/by-id/{row['id']}{at}", dict(recordedAt=row["recordedAt"])
    for path, answer in answers:
        if path.startswith("exception-stack-traces/") and isinstance(answer, dict) and "occurrences" in answer:
            for row in answer["occurrences"] or ():
                yield "POST", f"exception-stack-traces/by-id/{row['id']}?{path.split('?')[1]}", dict(recordedAt=row["recordedAt"])


def ask(c, asked):
    answers = []
    for method, path, body in asked:
        headers = {"Content-Type": "application/json", "Authorization": "Bearer " + c.token}
        c.conn.request(method, "/api/" + path, json.dumps(body).encode() if body is not None else None, headers)
        answer = c.conn.getresponse()
        raw = answer.read()
        if raw[:2] == b"\x1f\x8b":
            raw = gzip.decompress(raw)
        kind = answer.getheader("Content-Type", "")
        answers.append((answer.status, kind, json.loads(raw, object_pairs_hook=Fields) if "json" in kind and raw else raw))
    return answers


class Fields(dict):
    """An object that remembers the order of its fields."""
    def __init__(self, pairs):
        super().__init__(pairs)
        self.order = [k for k, _ in pairs]


def differences(a, b, at=""):
    if type(a) is not type(b) and not (isinstance(a, (int, float)) and isinstance(b, (int, float)) and a == b):
        yield f"{at}: {a!r:.120} / {b!r:.120}"
    elif isinstance(a, dict):
        if a.order != b.order:
            yield f"{at}: fields {a.order} / {b.order}"
        for key in a.keys() & b.keys():
            if key not in CLOCK:
                yield from differences(a[key], b[key], f"{at}.{key}")
    elif isinstance(a, list):
        if len(a) != len(b):
            yield f"{at}: {len(a)} / {len(b)} items"
        for i, (x, y) in enumerate(zip(a, b)):
            yield from differences(x, y, f"{at}[{i}]")
    elif a != b:
        yield f"{at}: {a!r:.160} / {b!r:.160}"


def main():
    reference, server = os.environ["REFERENCE"], os.environ["SERVER"]
    secret = secrets.token_hex(32)
    with tempfile.TemporaryDirectory() as root:
        stored = Path(root, "stored")
        stored.mkdir()
        with serve(reference, stored, secret) as c:
            bundle = c.register()
            org = bundle["organizations"][0]["id"]
            other = c.call("POST", "projects", dict(name="Billing", framework="opentelemetry"), status=201, scoped=True)
            web = c.call("POST", "projects", dict(name="Web", framework="react"), status=201, scoped=True)
            seed(c, other, web)
            token, project = c.token, c.project
        asked = list(requests(project, web["id"], org))
        both = []
        for name, binary in (("reference", reference), ("server", server)):
            copy = Path(root, name)
            shutil.copytree(stored, copy)
            with serve(binary, copy, secret) as c:
                c.token = token
                answers = ask(c, asked)
                if not both:
                    more = list(followups([(path, a[2]) for (_, path, _), a in zip(asked, answers)]))
                    extra = ask(c, more)
                    deeper = [r for r in followups([(path, a[2]) for (_, path, _), a in zip(more, extra)]) if r not in more]
                    asked += more + deeper
                    answers += extra + ask(c, deeper)
                    both.append(answers)
                else:
                    both.append(answers + ask(c, asked[len(answers):]) if len(answers) < len(asked) else answers)
        wrong = 0
        for request, a, b in zip(asked, *both):
            found = list(differences(a[2], b[2]))
            if a[0] != b[0] or a[1] != b[1]:
                found.insert(0, f"status {a[0]} {a[1]} / {b[0]} {b[1]}")
            if found:
                wrong += 1
                print(request[0], request[1], json.dumps(request[2]))
                for line in found[:int(os.getenv("DIFFERENCES", "6"))]:
                    print("   ", line)
        kinds = {}
        for (_, path, _), (status, _, answer) in zip(asked, both[0]):
            kind = kinds.setdefault(re.split("[?/]", path)[0], dict(asked=0, refused=0, empty=0))
            kind["asked"] += 1
            kind["refused"] += status != 200
            kind["empty"] += status == 200 and isinstance(answer, dict) and "data" in answer and not answer["data"]
        for name, kind in kinds.items():
            print(f"{name}: {kind['asked']} asked, {kind['refused']} refused by the reference, {kind['empty']} lists without rows")
        print(f"{len(asked)} requests compared, {wrong} differ")
    return wrong > 0


if __name__ == "__main__":
    sys.exit(main())
