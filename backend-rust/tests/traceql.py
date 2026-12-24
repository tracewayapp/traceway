"""TraceQL widget sources, their validation, Grafana Tempo import and SLO refusal behave like Go."""
import atexit
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import time
import unittest

from server import fresh, iso

# Answers of the Go backend, without timestamps. TRACEQL_RECORD=1 rewrites them
# from the server under test.
GOLDEN_FILE = Path(__file__).parent / "traceql_golden.json"
GOLDEN = json.loads(GOLDEN_FILE.read_text())
RECORD = os.getenv("TRACEQL_RECORD") == "1"


@atexit.register
def _record():
    if RECORD:
        lines = [json.dumps(k) + ": " + json.dumps(v, sort_keys=True, separators=(",", ":"))
                 for k, v in sorted(GOLDEN.items())]
        GOLDEN_FILE.write_text("{\n" + ",\n".join(lines) + "\n}\n")


def nano_iso(ns):
    seconds, rest = divmod(ns, 10**9)
    return datetime.fromtimestamp(seconds, timezone.utc).strftime("%Y-%m-%dT%H:%M:%S") + f".{rest:09d}Z"


def kv(key, value):
    if isinstance(value, bool):
        return dict(key=key, value=dict(boolValue=value))
    if isinstance(value, int):
        return dict(key=key, value=dict(intValue=str(value)))
    if isinstance(value, float):
        return dict(key=key, value=dict(doubleValue=value))
    return dict(key=key, value=dict(stringValue=value))


def span(trace, span_id, start, duration, *, name="op", service="api", kind=1, parent="",
         attrs=None, status=0, resource=None, events=()):
    """One stored span: start and duration in nanoseconds, ids as integers."""
    item = dict(traceId=f"{trace:032x}", spanId=f"{span_id:016x}", name=name, kind=kind,
                startTimeUnixNano=str(start), endTimeUnixNano=str(start + duration),
                attributes=[kv(k, v) for k, v in (attrs or {}).items()])
    if parent:
        item["parentSpanId"] = f"{parent:016x}"
    if status:
        item["status"] = dict(code=status)
    if events:
        item["events"] = [dict(name=name, timeUnixNano=str(start), attributes=[kv(k, v) for k, v in a.items()])
                          for name, a in events]
    return dict(service=service, resource=resource or {}, span=item)


def batch(spans):
    groups = {}
    for s in spans:
        key = (s["service"], json.dumps(s["resource"], sort_keys=True))
        groups.setdefault(key, []).append(s["span"])
    return dict(resourceSpans=[dict(
        resource=dict(attributes=[kv("service.name", service)] * (service is not None) +
                      [kv(k, v) for k, v in json.loads(res).items()]),
        scopeSpans=[dict(scope=dict(name="test"), spans=items)]) for (service, res), items in groups.items()])


def minute_now():
    return int(time.time()) // 60 * 60


class Base(unittest.TestCase):
    def setUp(self):
        self.c = self.enterContext(fresh())
        self.c.register()

    def call(self, method, path, body=None, status=200, **kw):
        return self.c.call(method, path, body, scoped=True, status=status, **kw)

    def store(self, spans, token=None):
        result = self.c.call("POST", "otel/v1/traces", batch(spans), token=token or self.c.ingest)
        self.assertNotIn("rejectedSpans", json.dumps(result))

    def query(self, queries, start, end, status=200, **extra):
        body = {"queries": queries, "from": nano_iso(start) if start > 10**12 else iso(start),
                "to": nano_iso(end) if end > 10**12 else iso(end), **extra}
        return self.call("POST", "metrics/query", body, status)

    def board(self, widgets, name="Board", status=201):
        return self.call("POST", "dashboards", dict(
            name=name, definition=dict(schemaVersion=1, widgets=widgets)), status)

    def grafana(self, doc, status=201):
        return self.call("POST", "dashboards/import/grafana", dict(grafana=doc), status)

    def golden(self, key, series):
        got = {k: [p["value"] for p in v] for k, v in series.items()}
        if RECORD:
            GOLDEN[key] = got
        else:
            self.assertEqual(got, GOLDEN[key], key)
        return got

    def sources(self, imported):
        widgets = self.call("GET", f"dashboards/{imported['dashboard']['id']}")["widgets"]
        return widgets


class WidgetSource(Base):
    def test_widget_source(self):
        now = minute_now()
        spans = []
        for i in range(1, 21):
            spans.append(span(i, 1, (now - i * 60) * 10**9 + 10**6, 10**9, name="GET /orders",
                              kind=2, attrs={"http.route": "/orders"}, status=2 if i % 4 == 0 else 0))
        self.store(spans)
        res = self.query([
            dict(type="traceql", query="{ status = error } | count_over_time() by (resource.service.name)"),
            dict(type="traceql", query="{ kind = server && span.http.route != nil } | quantile_over_time(duration, 0.95) by (span.http.route)"),
        ], now - 1200, now, intervalMinutes=10)["results"]
        self.assertEqual(len(res), 2)
        failures = res[0]["series"]['{"resource.service.name"="api"}']
        self.assertEqual([p["value"] for p in failures], [0, 3, 2])
        latency = res[1]["series"]['{p="0.95", "span.http.route"="/orders"}']
        self.assertEqual([p["value"] for p in latency], [1, 1])
        self.assertEqual(res[0]["name"], "{ status = error } | count_over_time() by (resource.service.name)")

        whole = [dict(type="traceql", query="{ kind = server } | count_over_time()", tagFilters={"server_name": "api"})]
        body = self.query(whole, now - 1200, now, wholeRange=True)
        self.assertEqual(body["results"][0]["series"]["__all__"][0]["value"], 20)
        whole[0]["tagFilters"]["server_name"] = "web"
        self.assertEqual(self.query(whole, now - 1200, now, wholeRange=True)["results"][0]["series"], {})
        whole[0]["query"] = "{ }"
        error = self.query(whole, now - 1200, now, 422, wholeRange=True)["error"]
        self.assertIn("metrics query", error)

    def test_query_errors(self):
        now = minute_now()
        cases = [
            ("", "a TraceQL source needs a query"),
            ("   ", "a TraceQL source needs a query"),
            ("{ }", "TraceQL: a widget needs a metrics query, such as { } | rate() by (resource.service.name)"),
            ("{ ", None),
            ("{} | rate() by (", None),
        ]
        for text, want in cases:
            error = self.query([dict(type="traceql", query=text)], now - 600, now, 422)["error"]
            if want:
                self.assertEqual(error, want)
            else:
                self.assertTrue(error.startswith("TraceQL: "), error)
        error = self.query([dict(type="traceql", query="{} | rate()")], now - 722 * 3600, now, 422)["error"]
        self.assertEqual(error, "TraceQL: the query range exceeds 721 hours")
        error = self.query([dict(type="traceql", query="")], now - 722 * 3600, now, 422)["error"]
        self.assertEqual(error, "a TraceQL source needs a query")
        error = self.query([dict(type="traceql", query="{} | rate()")], now - 600, now, 422,
                           intervalMinutes=1, **{"to": iso(now - 1200)})["error"]
        self.assertTrue(error, error)

    def test_instant_and_interval_alignment(self):
        now = minute_now()
        self.store([span(i, 1, (now - 30 * i - 15) * 10**9, 10**6) for i in range(1, 9)])
        q = "{} | count_over_time()"
        res = self.query([dict(type="traceql", query=q), dict(type="traceql", query=q, instant=True)],
                         now - 3600 - 30, now + 30, intervalMinutes=1)["results"]
        rng, inst = res[0]["series"]["__all__"], res[1]["series"]["__all__"]
        self.assertEqual(sum(p["value"] for p in rng), 8)
        self.assertTrue(all(p["timestamp"].endswith(":00Z") for p in rng), rng)
        self.assertEqual(inst, [dict(timestamp=iso(now + 30), value=8)])
        rate = self.query([dict(type="traceql", query="{} | rate()", instant=True)], now - 400, now)["results"]
        self.assertEqual(rate[0]["series"]["__all__"][0]["value"], 0.02)

    def test_typed_labels_and_scopes(self):
        now = minute_now()
        start = (now - 120) * 10**9
        self.store([
            span(1, 1, start, 10**9, name="root", attrs={"n": 1, "s": "1", "b": True, "e": ""}),
            span(1, 2, start + 10**6, 10**6, name="child", parent=1, attrs={"n": 2.5, "s": "#x"}),
            span(2, 1, start, 2 * 10**9, name="root", service="web", resource={"region": "eu"}),
        ])
        for query in ["{} | count_over_time() by (span.n)", "{} | count_over_time() by (span.s)",
                      "{} | count_over_time() by (span.b, span.e)",
                      "{} | count_over_time() by (resource.region)",
                      "{ name = \"root\" } | avg_over_time(duration) by (resource.service.name)",
                      "{} | max_over_time(duration) by (trace:rootName)",
                      "{} | histogram_over_time(duration)",
                      "{ } >> { name = \"child\" } | count_over_time()",
                      "{} | count_over_time() by (name) | topk(1)",
                      "{} | compare({ name = \"child\" })",
                      "{ span.n > 1 } | sum_over_time(span.n)",
                      "{} | min_over_time(duration) by (span:name)",
                      "{} | quantile_over_time(duration, 0.5, 0.9)"]:
            for extra in [dict(intervalMinutes=1), dict(wholeRange=True)]:
                res = self.query([dict(type="traceql", query=query)], now - 600, now, **extra)
                mode = "whole" if extra.get("wholeRange") else "range"
                self.golden(f"{mode} {query}", res["results"][0]["series"])
        filtered = self.query([dict(type="traceql", query="{} | count_over_time()",
                                    tagFilters={"region": "eu"})], now - 600, now, wholeRange=True)
        self.assertEqual(filtered["results"][0]["series"]["__all__"][0]["value"], 1)


class SharedDashboard(Base):
    def test_shared_dashboard_scope_and_labels(self):
        now = minute_now()
        spans = []
        for i, service in enumerate(["private-api", "private-worker"]):
            trace, start = i + 100, (now - 60) * 10**9
            spans.append(span(trace, 1, start, 10**9, name=service, service=service, attrs={"account": "two"}))
            spans.append(span(trace, 2, start + 10**6, 10**6, name="inside", service="", parent=1,
                              attrs={"account": "one", "first": "", "second": ""}))
        self.store(spans)
        board = self.board([dict(title="Spans", widgetType="line_chart", config=dict(sources=[
            dict(type="traceql", query="{} | count_over_time() by (trace:rootName,trace:rootService)",
                 tagFilters={"account": "two"}),
            dict(type="traceql", query="{} | compare({})")]))])
        wid = self.call("GET", f"dashboards/{board['id']}")["widgets"][0]["id"]
        link = self.call("POST", f"dashboards/{board['id']}/embed-token", dict(
            **{"from": iso(now - 3600), "to": iso(now)}, tagFilters={"account": "one"}), 201)
        raw = self.c.call("GET", f"embedded-dashboards/{link['dashboardUuid']}/widgets/{wid}",
                          token=link["token"])
        text = json.dumps(raw)
        self.assertNotIn("private-", text)
        self.assertNotIn("count_over_time", text)
        first, second = raw["results"]
        self.assertEqual((first["name"], second["name"]), ("TraceQL", "TraceQL"))
        self.assertEqual(list(first["series"]), ["__all__"])
        self.assertEqual(sum(p["value"] for p in first["series"]["__all__"]), 2)
        for key in ["span.first", "span.second"]:
            self.assertEqual(sum(key in label for label in second["series"]), 2, (key, second["series"]))


class Grafana(Base):
    def test_round_trip(self):
        end = minute_now()
        self.store([span(i + 1, 1, (end - (1 + 5 * i) * 60) * 10**9, 10**9, name="POST /orders",
                         service=service, kind=2)
                    for i, service in enumerate(["orders.api", "orders.api", "orders-api"])])
        doc = {"kind": "Dashboard", "spec": {
            "title": "Requests",
            "__inputs": [{"name": "DS_TEMPO", "type": "datasource", "pluginId": "tempo"}],
            "templating": {"list": [{"type": "query", "name": "svc", "current": {"value": "orders.api"}}]},
            "panels": [{"type": "timeseries", "title": "Orders", "datasource": {"uid": "${DS_TEMPO}"}, "targets": [
                {"queryType": "traceql", "query": "{resource.service.name =~ \"$svc\"} | count_over_time()",
                 "metricsQueryType": "instant"},
                {"queryType": "traceql", "query": "{kind=server} | count_over_time()",
                 "metricsQueryType": "range", "step": "15s"},
                {"queryType": "traceql", "query": "{kind=server}"}]}]}}
        imported = self.grafana(doc)
        self.assertEqual(imported["warnings"], [
            'Fixed $svc at the saved selection in panel "Orders". Traceway has no dashboard variables.',
            'The TraceQL query in panel "Orders" uses the dashboard interval instead of Grafana\'s step "15s".',
            'Skipped a Tempo query of panel "Orders": it searches traces, and a widget charts TraceQL metrics queries only.'])
        export = self.call("GET", f"dashboards/{imported['dashboard']['id']}/export")
        self.assertEqual(len(export["widgets"]), 1)
        export["name"] = "Reimported"
        reimport = self.call("POST", "dashboards/import", dict(data=export), 201)
        widgets = self.call("GET", f"dashboards/{reimport['dashboards'][0]['id']}")["widgets"]
        sources = widgets[0]["config"]["sources"]
        self.assertEqual(sources, [
            {"type": "traceql", "query": "{resource.service.name =~ \"orders\\\\.api\"} | count_over_time()",
             "instant": True},
            {"type": "traceql", "query": "{kind=server} | count_over_time()"}])
        res = self.query(sources, end - 900, end, intervalMinutes=5)["results"]
        total, intervals = res[0]["series"]["__all__"], res[1]["series"]["__all__"]
        self.assertEqual([p["value"] for p in total], [2])
        self.assertEqual([p["value"] for p in intervals], [0, 1, 1, 1])

    def test_tempo_panels(self):
        doc = {"title": "Traces",
               "templating": {"list": [{"name": "service", "type": "query", "current": {"value": "checkout"}},
                                       {"name": "route", "type": "query", "current": {"value": "$__all"}}]},
               "panels": [
                   {"type": "timeseries", "title": "Error rate", "datasource": {"type": "tempo", "uid": "t"},
                    "targets": [{"queryType": "traceql", "legendFormat": "errors",
                                 "query": "{ resource.service.name = \"$service\" && status = error } | rate()"}]},
                   {"type": "table", "title": "Slow traces", "datasource": {"type": "tempo", "uid": "t"},
                    "targets": [{"queryType": "traceql", "query": "{ duration > 1s }"}]},
                   {"type": "timeseries", "title": "Builder", "datasource": {"type": "tempo", "uid": "t"},
                    "targets": [{"queryType": "traceqlSearch", "query": "{}"}]},
                   {"type": "timeseries", "title": "By route", "datasource": {"type": "tempo", "uid": "t"},
                    "targets": [{"queryType": "traceql", "query": "{ span.http.route =~ \"$route\" } | rate()"}]}]}
        imported = self.grafana(doc)
        widgets = self.sources(imported)
        self.assertEqual([w["title"] for w in widgets], ["Error rate"])
        self.assertEqual(widgets[0]["config"]["sources"], [dict(
            type="traceql", query='{ resource.service.name = "checkout" && status = error } | rate()', label="errors")])
        self.assertEqual(imported["warnings"], [
            'Fixed $service at the saved selection in panel "Error rate". Traceway has no dashboard variables.',
            'Skipped a Tempo query of panel "Slow traces": it searches traces, and a widget charts TraceQL metrics queries only.',
            'Skipped panel "Slow traces": no convertible queries.',
            'Skipped a Tempo query of panel "Builder": only TraceQL queries written as text can be converted.',
            'Skipped panel "Builder": no convertible queries.',
            'Skipped a Tempo query of panel "By route": it uses an embedded variable or a variable without a saved selection. Traceway has no dashboard variables.',
            'Skipped panel "By route": no convertible queries.'])

    def test_variable_bounds(self):
        templating = {"list": [{"name": "svc", "current": {"value": "web"}},
                               {"name": "big", "current": {"value": "x" * 9998}}]}

        def convert(query):
            self.n = getattr(self, "n", 0) + 1
            doc = {"title": f"D{self.n}", "templating": templating, "panels": [
                {"type": "timeseries", "title": "P", "datasource": {"type": "tempo"},
                 "targets": [{"query": query}]},
                {"type": "timeseries", "title": "Keep", "targets": [{"expr": "up"}]}]}
            imported = self.grafana(doc)
            sources = [s for w in self.sources(imported) for s in w["config"]["sources"]]
            return [s["query"] for s in sources if s["type"] == "traceql"], imported["warnings"]

        self.assertEqual(convert("{name = `$svc`} | rate()"), (['{name = "web"} | rate()'], [
            'Fixed $svc at the saved selection in panel "P". Traceway has no dashboard variables.']))
        self.assertEqual(convert("{name =~ `[[svc:regex]]`} | rate()")[0], ['{name =~ "web"} | rate()'])
        for q, why in [("{name = `$missing`} | rate()", "it uses an embedded variable"),
                       ("{name =~ `[[missing:regex]]`} | rate()", "it uses an embedded variable"),
                       ("{name = `[[svc:raw]]`} | rate()", "it uses an embedded variable"),
                       ("{name =~ \"$svc.*\"} | rate()", "it uses an embedded variable"),
                       ("{name = \"$big\" || name = \"$big\"} | rate()", "the query exceeds 16384 bytes"),
                       ("{name = \"x} | rate()", "unterminated string"),
                       ("{name = \"x\"} | rate() $x", "unresolved dashboard variable"),
                       ("{name = } | rate()", None),
                       ("   ", "no TraceQL text"),
                       ("x" * 16385, "the query exceeds 16384 bytes")]:
            queries, warnings = convert(q)
            self.assertEqual(queries, [], q)
            self.assertTrue(warnings[0].startswith('Skipped a Tempo query of panel "P": '), warnings)
            if why:
                self.assertIn(why, warnings[0])

    def test_mixed_targets(self):
        doc = {"__inputs": [{"name": "DS_TRACES", "type": "datasource", "pluginId": "tempo"}],
               "templating": {"list": [{"name": "env", "current": {"value": ["prod.east", "canary"]}},
                                       {"name": "service", "current": {"value": "api"}},
                                       {"name": "traces", "type": "datasource", "query": "tempo"}]},
               "panels": [{"type": "timeseries", "datasource": {"type": "mixed"}, "targets": [
                   {"datasource": {"type": "custom"}, "query": {"mode": "sql"}, "queryType": 3},
                   {"datasource": "Prometheus", "expr": "up{job=\"$service\"}"},
                   {"datasource": "Loki", "expr": "sum(rate({service_name=\"$service\"}[1m]))"},
                   {"datasource": "${DS_TRACES}", "query": "{ span.env =~ \"${env:regex}\" } | rate()"},
                   {"datasource": {"uid": "$traces"}, "query": "{ name != \"[[service]]\" } | count_over_time()"},
                   {"datasource": "Tempo", "query": "{ name = \"prefix-$service\" } | rate()"},
                   {"datasource": "Tempo", "query": {"mode": "builder"}}]}]}
        imported = self.grafana(doc)
        sources = self.sources(imported)[0]["config"]["sources"]
        self.assertEqual([(s["type"], s["query"]) for s in sources], [
            ("promql", 'up{job="api"}'), ("logql", 'sum(rate({service_name="api"}[1m]))'),
            ("traceql", '{ span.env =~ "prod\\\\.east|canary" } | rate()'),
            ("traceql", '{ name != "api" } | count_over_time()')])
        joined = " ".join(imported["warnings"])
        for want in ["embedded variable", "only TraceQL queries written as text"]:
            self.assertIn(want, joined)
        self.assertNotIn("only Prometheus", joined)

    def test_mode_and_missing_datasource(self):
        doc = {"panels": [{"type": "timeseries", "targets": [
            {"queryType": "traceql", "query": "{} | rate()"},
            {"queryType": "traceql", "query": "{} | rate()", "metricsQueryType": "unknown"},
            {"queryType": "traceql", "query": "{} | rate()", "metricsQueryType": {}},
            {"queryType": "traceql", "query": "{} | rate()", "hide": True},
            {"queryType": "traceql", "datasource": {"type": "custom"}, "query": "{} | rate()"},
            {"queryType": "traceql", "query": "{} | rate()", "step": 15},
            {"queryType": "traceql", "query": "{} | rate()", "metricsQueryType": "instant", "step": "1m"},
            {"queryType": "traceql", "query": "{} | rate()", "step": " "},
            {"queryType": None, "query": None, "datasource": {"type": "tempo"}},
            {"datasource": {"type": "elasticsearch"}, "expr": "x"}]}]}
        imported = self.grafana(doc)
        self.assertEqual(imported["warnings"], [
            'Skipped a Tempo query of untitled panel: expected range or instant mode.',
            'Skipped a Tempo query of untitled panel: expected range or instant mode.',
            'Skipped a Tempo query of untitled panel: no TraceQL text.',
            'Skipped a query of untitled panel: only Prometheus, Loki and Tempo queries can be converted.'])
        sources = self.sources(imported)[0]["config"]["sources"]
        self.assertEqual(sources, [dict(type="traceql", query="{} | rate()")] * 2 +
                         [dict(type="traceql", query="{} | rate()", instant=True),
                          dict(type="traceql", query="{} | rate()")])

    def test_wrapped_and_invalid_roots(self):
        panel = {"type": "timeseries", "title": "T", "targets": [{"expr": "up"}]}
        self.assertEqual(self.grafana({"dashboard": {"title": "Inner", "panels": [panel]}})["dashboard"]["name"], "Inner")
        self.assertEqual(self.grafana({"kind": "Dashboard", "spec": {"title": "Spec", "panels": [panel]}})["dashboard"]["name"], "Spec")
        self.assertEqual(self.grafana({"kind": "Other", "spec": {"title": "Spec", "panels": [panel]},
                                       "title": "Root", "panels": [panel]})["dashboard"]["name"], "Root")
        for bad in [{"kind": 1, "panels": [panel]}, {"spec": "x", "panels": [panel]}]:
            self.assertEqual(self.grafana(bad, 422)["error"], "The file is not a valid Grafana dashboard export.")
        self.assertEqual(self.grafana({"kind": "Dashboard", "spec": {}}, 422), {
            "error": "No panels could be converted from this Grafana dashboard.",
            "warnings": ["No panels found. Export the dashboard in Grafana’s Classic JSON format."]})
        search = {"title": "S", "panels": [{"type": "table", "title": "Slow", "datasource": {"type": "tempo"},
                                            "targets": [{"queryType": "traceql", "query": "{ duration > 1s }"}]}]}
        self.assertEqual(self.grafana(search, 422), {
            "error": "No panels could be converted from this Grafana dashboard.",
            "warnings": ['Skipped a Tempo query of panel "Slow": it searches traces, and a widget charts TraceQL metrics queries only.',
                         'Skipped panel "Slow": no convertible queries.']})


TRACES = 40
SERVER, CLIENT, CONSUMER = 2, 3, 5


def tspan(trace, i, start_ns, dur_ms, **kw):
    """A span of a test trace as tracequery's tests build it."""
    return span(trace + 1, (trace + 1) << 32 | i + 1, start_ns + kw.pop("start_ms", 0) * 10**6,
                dur_ms * 10**6, parent=(trace + 1) << 32 | kw.pop("parent") + 1 if "parent" in kw else "",
                **kw)


class Engine(Base):
    """tracequery's engine and metrics tests, through the widget API."""

    def setUp(self):
        super().setUp()
        self.t0 = (int(time.time()) // 3600 - 24) * 3600
        t0 = self.t0 * 10**9
        spans = []
        for i in range(TRACES):
            route = "/users" if i % 2 else "/orders"
            error = i % 5 == 0
            start = t0 + i * 30 * 10**9
            spans.append(tspan(i, 0, start, 100 + i, name="GET " + route, kind=SERVER,
                               attrs={"http.route": route, "http.status_code": 200 + (i % 5 // 4) * 300}))
            spans.append(tspan(i, 1, start, 10 * (i % 10 + 1), name="SELECT", parent=0, start_ms=10, kind=CLIENT,
                               status=2 if error else 0, attrs={"db.system": "postgresql"},
                               events=[("exception", {"exception.message": "deadlock"})] if error else ()))
            if i % 4 == 0:
                spans.append(tspan(1000 + i, 0, start + 10**9, 50, name="sync", service="worker", kind=CONSUMER))
        self.store(spans)
        self.store([tspan(0, 0, t0, 1, name="GET /orders", kind=SERVER)])
        other = self.call("POST", "projects", dict(name="Other", framework="opentelemetry"), 201)
        self.store([tspan(5000, 0, t0, 1, name="GET /orders", kind=SERVER)], token=other["token"])

    def count(self, query, start, end):
        series = self.query([dict(type="traceql", query=query)], start, end, wholeRange=True)["results"][0]["series"]
        return [p["value"] for p in series.get("__all__", [])]

    def test_filters(self):
        t0 = self.t0
        for query, want in [
            ('{ trace:id = "0000000000000000000000000000000A" }', 2),
            ('{ "00000000-0000-0000-0000-00000000000A" = trace:id }', 2),
            ('{ trace:id != "0000000000000000000000000000000A" }', 2 * TRACES + TRACES // 4 - 2),
            ("{ }", 2 * TRACES + TRACES // 4),
            ('{ resource.service.name = "worker" }', TRACES // 4),
            ("{ status = error }", TRACES // 5),
            ('{ span.http.route = "/users" }', TRACES // 2),
            ("{ .http.status_code = 500 }", TRACES // 5),
            ("{ kind = server } > { status = error }", TRACES // 5),
            ('{ event.exception.message = "deadlock" }', TRACES // 5),
            ("{ duration >= 100ms && kind = client }", TRACES // 10),
            ("{ } | count() = 2", 2 * TRACES),
            ('{ name = "GET /orders" && duration = 1ms }', 0),
            ('{ name = "GET /users" } || { resource.service.name = "worker" }', TRACES // 2 + TRACES // 4),
        ]:
            got = self.count(query + " | count_over_time()", t0 - 60, t0 + 3600)
            self.assertEqual(got, [want] if want else [], query)

    def test_metrics(self):
        t0 = self.t0
        for query, want in [
            ("{ kind = server } | count_over_time()", {"__all__": [1, 10]}),
            ("{ kind = server } | rate() by (span.http.route)",
             {'{"span.http.route"="/orders"}': [1 / 300, 10 / 600], '{"span.http.route"="/users"}': [0, 10 / 600]}),
            ("{ status = error } | count_over_time() by (resource.service.name)",
             {'{"resource.service.name"="api"}': [0, 2]}),
            ("{ kind = client } | max_over_time(duration)", {"__all__": [0.1]}),
            ("{ kind = client } | quantile_over_time(duration, 0.5)", {'{p="0.5"}': [0.055]}),
            ("{ kind = server } > { status = error } | count_over_time()", {"__all__": [0, 2]}),
            ('{ resource.service.name = "worker" } | count_over_time() | topk(1)', {"__all__": [0, 3]}),
        ]:
            series = self.query([dict(type="traceql", query=query)], t0, t0 + 300, intervalMinutes=5)["results"][0]["series"]
            got = {k: [p["value"] for p in v] for k, v in series.items()}
            self.assertEqual(got.keys(), want.keys(), query)
            for k, values in want.items():
                self.assertEqual(len(got[k]), len(values), (query, got))
                for a, b in zip(got[k], values):
                    self.assertAlmostEqual(a, b, msg=(query, got))
        for query in ["{ kind = client } | compare({ status = error }, 1)",
                      "{ kind = client } | histogram_over_time(duration) by (resource.service.name)"]:
            series = self.query([dict(type="traceql", query=query)], t0, t0 + 300, intervalMinutes=5)["results"][0]["series"]
            self.golden("engine " + query, series)
        rate = self.query([dict(type="traceql", query="{ kind = server } | rate()")],
                          t0 - 1, t0 + 599, wholeRange=True)["results"][0]["series"]["__all__"]
        self.assertEqual([p["value"] for p in rate], [20 / 600])

    def test_missing_buckets_and_boundaries(self):
        t0 = self.t0
        for fn in ["rate()", "count_over_time()"]:
            series = self.query([dict(type="traceql", query="{status=error} | " + fn)], t0, t0 + 60,
                                intervalMinutes=1)["results"][0]["series"]["__all__"]
            self.assertEqual(len(series), 2)
            self.assertEqual(series[0]["value"], 0)
            self.assertNotEqual(series[1]["value"], 0)
        start, end = t0 * 10**9 + 10**6, t0 * 10**9 + 20 * 10**6
        for text in ["{kind=server} > {}", '{name="SELECT"} && {kind=server}', '{name="SELECT"} &< {kind=server}']:
            self.assertEqual(self.count(text + " | count_over_time()", start, end), [1], text)

    def test_long_predicate(self):
        def query(terms):
            return "{" + 'name="a" || ' * (terms - 1) + 'name="sync"}'
        self.assertEqual(self.count(query(120) + " | count_over_time()", self.t0 - 60, self.t0 + 3600), [TRACES // 4])
        with self.assertRaisesRegex(AssertionError, "nests more than 250"):
            self.count(query(1050) + " | count_over_time()", self.t0 - 60, self.t0 + 3600)


class Storage(Base):
    """The span reads of every store, as otel_span_traceql_test and metrics_sqlite_test check them."""

    def test_conditions_and_retries(self):
        base = minute_now() - 3600
        b = base * 10**9

        def s(trace, i, name, svc, offset, dur, kind, status=0, attrs=None):
            return span(trace, i, b + offset, dur, name=name, service=svc, kind=kind, status=status, attrs=attrs)
        rows = [
            s(1, 1, "GET /a", "api", 0, 100 * 10**6, SERVER, attrs={"http.status_code": 200}),
            s(1, 2, "SELECT", "api", 10**9, 2 * 10**9, CLIENT, 2, {"db.system": "postgresql"}),
            s(2, 1, "GET /b", "web", 120 * 10**9, 10**6, SERVER,
              attrs={"http.status_code": 500.0, "zero": -0.0, "tags": ["x", "y"]}),
            s(3, 1, "job", "worker", 240 * 10**9, 10**9, CONSUMER, 1),
            s(1, 3, "late", "api", 20 * 3600 * 10**9, 10**6, 1),
        ]
        rows[2]["span"]["attributes"][2] = dict(key="tags", value=dict(arrayValue=dict(values=[
            dict(stringValue="x"), dict(stringValue="y")])))
        self.store(rows)
        other = self.call("POST", "projects", dict(name="Other", framework="opentelemetry"), 201)
        self.store(rows[:1], token=other["token"])

        def names(where, start=base - 60, end=base + 600):
            q = "{" + where + "} | count_over_time() by (name)"
            series = self.query([dict(type="traceql", query=q)], start, end, wholeRange=True)["results"][0]["series"]
            return ",".join(sorted(k.split('"')[1] for k in series for _ in range(int(series[k][0]["value"]))))
        for where, want in [
            ("", "GET /a,GET /b,SELECT,job"),
            ('name = "SELECT"', "SELECT"),
            ('name != "SELECT"', "GET /a,GET /b,job"),
            ('resource.service.name = "web"', "GET /b"),
            ("status = error", "SELECT"),
            ("kind != server", "SELECT,job"),
            ("duration >= 1s", "SELECT,job"),
            (f'trace:id = "{2:032x}"', "GET /b"),
            ('span.db.system = "postgresql"', "SELECT"),
            ("span.http.status_code = 200", "GET /a"),
            ("span.http.status_code = 500", "GET /b"),
            ("span.zero = 0", "GET /b"),
            ('resource.service.name = "api" && kind = client', "SELECT"),
            ('resource.service.name = "worker" || status = error', "SELECT,job"),
        ]:
            self.assertEqual(names(where), want, where)
        tags = self.query([dict(type="traceql", query='{span.tags = "x"} | count_over_time()')],
                          base - 60, base + 600, wholeRange=True)["results"][0]["series"]
        self.golden("storage array attribute", tags)
        whole = self.query([dict(type="traceql", query="{status = error} >> {} | count_over_time() by (trace:rootName)")],
                           base - 60, base + 600, wholeRange=True)["results"][0]["series"]
        self.golden("storage whole traces", whole)

        retry = s(1, 2, "SELECT", "api", 10**9, 3 * 10**9, CLIENT, 0, {"db.system": "postgresql"})
        self.store([retry])
        self.assertEqual(names("status = error"), "")
        moved = s(1, 1, "GET /a", "api", 660 * 10**9, 1100 * 10**6, SERVER, attrs={"http.status_code": 200})
        self.store([moved])
        self.assertEqual(names('name = "GET /a"'), "")
        self.assertEqual(names("", (base + 1) * 10**9 - 999_999_999, (base + 1) * 10**9 - 1), "")

    def test_retry_window(self):
        t0 = minute_now() - 3600
        for i, offset in enumerate([-60, 60]):
            self.store([tspan(i, 0, t0 * 10**9, 1, name="old")])
            self.store([tspan(i, 0, (t0 + offset) * 10**9, 2, name="new")])
        for query in ['{name="old"} | count_over_time()', '{} | {name="old"} | count_over_time()']:
            series = self.query([dict(type="traceql", query=query)], t0 - 1, t0 + 1, wholeRange=True)["results"][0]["series"]
            self.assertEqual(series, {}, query)

    def test_duplicate_attribute_and_large_average(self):
        t0 = minute_now() - 3600
        dup = tspan(1, 0, t0 * 10**9, 0)
        dup["span"]["attributes"] = [kv("key", "one"), kv("key", "two")]
        self.store([dup])
        for query, want in [('{span.key="one"} | count_over_time()', []),
                            ('{} | {span.key="one"} | count_over_time()', []),
                            ('{span.key="two"} | count_over_time()', [1]),
                            ('{} | {span.key="two"} | count_over_time()', [1])]:
            series = self.query([dict(type="traceql", query=query)], t0 - 1, t0 + 1, wholeRange=True)["results"][0]["series"]
            self.assertEqual([p["value"] for p in series.get("__all__", [])], want, query)
        t1 = t0 + 600
        self.store([tspan(10 + i, 0, (t1 + i) * 10**9, 0, attrs={"v": v}) for i, v in enumerate([1e308, 1e308, -1e308])])
        for fn, start, want in [("avg_over_time", -1, [1e308]), ("avg_over_time", 0, [0]), ("sum_over_time", -1, [])]:
            series = self.query([dict(type="traceql", query="{} | " + fn + "(span.v)")], t1 + start, t1 + start + 2,
                                wholeRange=True)["results"][0]["series"]
            self.assertEqual([p["value"] for p in series.get("__all__", [])], want, (fn, start))

    def test_scope(self):
        t0 = minute_now() - 3600
        t = t0 * 10**9
        self.store([
            tspan(1, 0, t, 0, name="outside", service="", resource={"account": "b"}),
            tspan(1, 1, t, 1, name="inside", service="", parent=0, start_ms=1000, attrs={"account": "a"}),
            tspan(1, 2, t, 0, name="conflict", service="", parent=1, start_ms=2000, resource={"account": "b"},
                  attrs={"account": "a"}),
        ])
        for text, want in [('{trace:rootName = "outside"} | count_over_time()', 0),
                           ("{trace:duration > 100ms} | count_over_time()", 0),
                           ("{childCount > 0} | count_over_time()", 0),
                           ("{} | count_over_time() by (trace:rootService)", 1)]:
            series = self.query([dict(type="traceql", query=text, tagFilters={"account": "a"})], t0 - 1, t0 + 60,
                                wholeRange=True)["results"][0]["series"]
            self.assertEqual(len(series), want, (text, series))
            if want:
                self.golden("scope " + text, series)

    def test_native_identity_and_debug_ids(self):
        t0 = minute_now() - 3600
        root, child = "00000000-0000-0000-0000-000000000002", "00000000-0000-0000-0000-000000000003"
        self.c.call("POST", "report", dict(collectionFrames=[dict(traces=[dict(
            id=root, endpoint="root", recordedAt=iso(t0), duration=10**9, isTask=True,
            spans=[dict(id=child, name="child", startTime=iso(t0), duration=10**8)])])]), token=self.c.ingest)
        r, c = root.replace("-", ""), child.replace("-", "")
        for text in [f'{{span:id = "{r}"}} > {{span:parentID = "{r}"}}',
                     f'{{span.traceway.native.span_id = "{c}"}}',
                     f'{{span.traceway.native.parent_span_id = "{r}"}}']:
            series = self.query([dict(type="traceql", query=text + " | count_over_time() by (span:id)")],
                                t0 - 1, t0 + 1, wholeRange=True)["results"][0]["series"]
            self.assertEqual({k: [p["value"] for p in v] for k, v in series.items()},
                             {f'{{"span:id"="{c}"}}': [1]}, text)
        attrs = {"traceway.debug_ids": "private"}
        hidden = tspan(7, 0, (t0 + 600) * 10**9, 0, name="root", resource=attrs, attrs=attrs,
                       events=[("e", attrs)])
        self.store([hidden])
        for text in ["{} | compare({})", "{} | count_over_time() by (span.traceway.debug_ids)",
                     "{event.traceway.debug_ids != nil} | count_over_time()"]:
            series = self.query([dict(type="traceql", query=text)], t0 + 599, t0 + 601, wholeRange=True)["results"][0]["series"]
            self.assertNotIn("private", json.dumps(series), text)
            if text.startswith("{event."):
                self.assertEqual(series, {})


class Validation(Base):
    def test_widgets(self):
        def widget(source, widget_type="line_chart"):
            return dict(title="W", widgetType=widget_type, config=dict(sources=[source]))
        board = self.board([widget(dict(type="traceql", query="{} | rate()", instant=True))])
        for source, wt, want in [
            (dict(type="traceql", query=""), "line_chart", "a TraceQL source needs a query"),
            (dict(type="traceql", query="{}"), "line_chart",
             "TraceQL: a widget needs a metrics query, such as { } | rate() by (resource.service.name)"),
            (dict(type="traceql", query="{} | rate()"), "rating_bar",
             "Rating Bar and Breakdown Table widgets take metric sources only."),
            (dict(type="traceql", query="{} | rate()", instant="yes"), "line_chart", "Invalid widget configuration."),
            (dict(type="traceql", query="{ .a = }"), "line_chart", None),
        ]:
            error = self.board([widget(source, wt)], name=f"B{len(want or '')}{wt}", status=422)["error"]
            error2 = self.call("POST", f"dashboards/{board['id']}/widgets", widget(source, wt), 422)["error"]
            self.assertEqual(error, error2)
            if want:
                self.assertEqual(error, want)
            else:
                self.assertTrue(error.startswith("TraceQL: "), error)

    def test_slo_refuses_traceql(self):
        body = dict(name="T", windowDays=7, targetPercent=99, sliKind="metric", bucketMinutes=5,
                    sliConfig=dict(type="traceql", query="{} | count_over_time()", operator="lt", threshold=2))
        self.assertEqual(self.call("POST", "slos", body, 422)["error"], "Choose promql or logql for a query source.")
        self.assertEqual(self.call("POST", "slos/preview", body, 422)["error"],
                         "Choose promql or logql for a query source.")


if __name__ == "__main__":
    unittest.main()
