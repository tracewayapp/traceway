#!/usr/bin/env python3
"""Compares dashboards, metric queries, saved filters and SLOs of two servers.

Like compare_reads.py, but the requests also write: both servers start from the same database files and go through the same
steps. Ids and times a server makes up are replaced by their order of appearance before the answers are compared.
WITHOUT_QUERIES=1 leaves out the widgets, imports and SLOs that hold a PromQL, LogQL or TraceQL query.

    REFERENCE=/path/to/traceway-go SERVER=backend-java/bin/traceway-java python3 backend-java/tools/compare_dashboards.py
"""
import itertools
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

from compare_reads import AT, NOW, Fields, attributes, differences, seed
from server import iso, serve

MADE_UP = re.compile(r"w_[0-9a-f]{8}|eyJ[\w-]+\.[\w-]+\.[\w-]+")
PARAMETER = r"(?<=/)(\\d+|x|w_none|<widget \\d+>|[0-9a-f-]{36})(?=/|$)"
CLOCK = {"createdAt", "updatedAt", "computedAt", "expiresAt", "expiresInSeconds", "from", "to", "lastBucketAt", "historyFrom",
         "nextComputeAt", "sliSince"}
SOURCE = dict(type="metric", name="system.cpu.utilization", aggregation="avg")


def widget(title="CPU", kind="line_chart", **config):
    return dict(title=title, widgetType=kind, config=config or dict(sources=[SOURCE]))


def distributions():
    """Counters, explicit and exponential histograms of two services, a sample a minute."""
    out = []
    for h, host in enumerate(("web-1", "web-2")):
        times = [NOW - 60 * m - 5 for m in range(1, 80)]
        stamp = [dict(timeUnixNano=str(t * 10**9), startTimeUnixNano=str((t - 60) * 10**9)) for t in times]
        rows = [dict(name="jobs.done", unit="{job}", sum=dict(isMonotonic=True, aggregationTemporality=2, dataPoints=[
                    dict(s, asInt=str((79 - i) * 7 % 400), attributes=attributes(dict(queue=q)))
                    for i, s in enumerate(stamp) for q in ("mail", "sms")])),
                dict(name="rpc.duration", unit="ms", histogram=dict(aggregationTemporality=1, dataPoints=[
                    dict(s, count="6", sum=60.5 + i, min=0.5, max=99.5, explicitBounds=[1, 10, 100],
                         bucketCounts=["1", str(i % 3), str(5 - i % 3), "0"], attributes=attributes(dict(route=f"/r{i % 4}")))
                    for i, s in enumerate(stamp)])),
                dict(name="rpc.size", unit="By", exponentialHistogram=dict(aggregationTemporality=1, dataPoints=[
                    dict(s, count="7", sum=900.0, min=2.0, max=400.0, scale=3, zeroCount="1",
                         positive=dict(offset=8, bucketCounts=["1", "0", "2", "3"]), attributes=attributes(dict(route="/r")))
                    for i, s in enumerate(stamp)]))]
        out.append(dict(resource=dict(attributes=attributes({"service.name": host})), scopeMetrics=[dict(metrics=rows)]))
    return dict(resourceMetrics=out)


def metric_reads(ask):
    names = {"system.cpu.utilization": ["state", "server_name"], "system.network.io": ["device", "direction"], "jobs.done": ["queue"],
             "rpc.duration": ["route"], "rpc.size": ["route"], "missing.metric": ["x"]}
    aggregations = ["", "avg", "min", "max", "sum", "count", "last", "rate", "p50", "p75", "p90", "p95", "p99", "good_ratio"]
    windows = [(NOW - 5400, NOW), (AT + 7, NOW - 13), (NOW - 86400 * 9, NOW), (NOW - 60, NOW - 60)]
    pick = random.Random(3)
    for (name, groups), aggregation in itertools.product(names.items(), aggregations):
        for whole in (False, True, False, True, False, True):
            item = dict(name=name, aggregation=aggregation, groupBy=pick.choice(["", "nothing", *groups]))
            if pick.random() < .4:
                item["tagFilters"] = {pick.choice(groups): pick.choice(["idle", "eth0", "mail", "/r1", "web-1"])}
            if aggregation == "good_ratio":
                item["threshold"] = pick.choice([None, 0, 10, 12.5])
            start, end = pick.choice(windows)
            ask("POST", "metrics/query", {"queries": [item], "from": iso(start), "to": iso(end), "wholeRange": whole,
                                          "intervalMinutes": pick.choice([0, 1, 5, 7, 60])})
    window = {"from": iso(NOW - 5400), "to": iso(NOW)}
    for body in [dict(window, queries=[]), dict(window), dict(window, queries=[None]), dict(window, queries=[dict(name="")]),
                 dict(window, queries=[dict(name="x", aggregation="med\"ian")]), dict(window, queries=[SOURCE] * 51),
                 dict(window, queries=[SOURCE], intervalMinutes=527041), dict(window, queries=[SOURCE], intervalMinutes=-1),
                 dict(window, queries=[dict(SOURCE, tagFilters={f"k{i}": "v" for i in range(21)})]),
                 dict(window, queries=[dict(SOURCE, tagFilters="x")]), dict(queries=[SOURCE]),
                 {"queries": [SOURCE], "from": window["to"], "to": window["from"]},
                 {"queries": [SOURCE], "from": iso(NOW - 732 * 86400), "to": iso(NOW)},
                 {"queries": [SOURCE], "from": "yesterday", "to": iso(NOW)}, [], "x"]:
        ask("POST", "metrics/query", body)
    for name in ["rpc.duration", "missing", ""]:
        ask("POST", "metrics/exemplars", dict(window, name=name))
    span = f"from={quote(iso(NOW - 5400))}&to={quote(iso(NOW))}"
    for path in ["metrics/discover", f"metrics/discover?{span}", "metrics/discover?from=x", "metrics/discover/instances",
                 f"metrics/discover/instances?{span}", "metrics/discover/tags", "metrics/discover/tags?name=rpc.duration",
                 f"metrics/discover/tags?name=rpc.duration&key=route&{span}", "metrics/discover/tags?name=jobs.done&key=nope",
                 "metrics/discover/tags?key=route", "metrics/discover/org", "metrics/discover/org?organizationId=1",
                 "metrics/discover/org?organizationId=999", *(f"metrics/{kind}{query}" for kind in ("application", "server", "stats")
                 for query in ("", f"?fromDate={quote(iso(AT))}&toDate={quote(iso(NOW))}", "?fromDate=bad"))]:
        ask("GET", path)
    for body in [dict(name="jobs.done", metricType="counter", unit="{job}", description="Finished"), dict(name="jobs.done", unit="s"),
                 dict(name="unknown.metric", metricType="gauge"), dict(name="jobs.done", metricType="odd"), {}, []]:
        ask("PUT", "metrics/registry", body)
    ask("GET", "metrics/discover")


QUERIES = [("promql", q) for q in (
               "avg(system_cpu_utilization) by (state)", "rate(jobs_done[$__rate_interval])", 'sum(jobs_done{queue=~"mail|sms"})',
               '{"system.network.io", direction="receive"}', "histogram_quantile(0.9, sum(rate(rpc_duration[$__rate_interval])))",
               "rate(rpc_duration[5m])", "vector(42)", "missing_metric", "up[5m]", "up(", "", "rate(jobs_done[$nope])", '"text"',
               "count_over_time(jobs_done[$__range])", "sum(jobs_done) / 0", "x" * 17000)] + [("logql", q) for q in (
               'sum(count_over_time({service_name=~".+"}[$__auto]))', 'sum by (detected_level) (count_over_time({service_name=~".+"}[5m]))',
               'rate({service_name=~".+"} |= "a" [$__auto])', '{service_name=~".+"}', "", "{", 'sum(count_over_time({a="$x"}[1m]))',
               'topk(1, sum by (service_name) (bytes_over_time({service_name=~".+"}[10m])))')] + [("traceql", q) for q in (
               "{} | rate()", "{} | count_over_time() by (resource.service.name)", "{ status = error } | rate()",
               "{} | quantile_over_time(duration, .5, .9)", "{}", "{", "", "{} | avg_over_time(duration) by (name)")]


def query_sources(ask, one):
    window = {"from": iso(NOW - 5400), "to": iso(NOW)}
    for kind, query in QUERIES:
        source = dict(type=kind, query=query)
        ask("POST", one + "/widgets", widget(kind + query[:20], sources=[source]))
        for extra in [{}, dict(intervalMinutes=5), dict(wholeRange=True)]:
            ask("POST", "metrics/query", dict(window, queries=[source], **extra))
        ask("POST", "metrics/query", dict(window, queries=[dict(source, tagFilters=dict(server_name="web-1")), SOURCE]))
        ask("POST", "metrics/query", dict(window, queries=[dict(source, instant=True)]))
        objective = dict(type=kind, query=query, operator="lt", threshold=2)
        for minutes in (1, 5):
            ask("POST", "slos/preview", dict(sliKind="metric", sliConfig=objective, bucketMinutes=minutes))
        ask("POST", "slos", dict(name=kind, targetPercent=90, windowDays=7, sliKind="metric", sliConfig=objective, bucketMinutes=5))
        panel = dict(type="timeseries", title="P", datasource=dict(type=dict(promql="prometheus", logql="loki", traceql="tempo")[kind]),
                     targets=[dict(refId="A", expr=query, query=query, queryType="traceql", legendFormat="{{state}}")])
        ask("POST", "dashboards/import/grafana", dict(grafana=dict(title=kind + " board", panels=[panel, dict(panel, type="gauge")])))
    ask("GET", "dashboards/library")
    ask("GET", one)


def saved_filters(ask):
    for body in [dict(page="logs", name=" Errors ", query="?level=error&attr=a%3Db&junk=1"), dict(page="logs", name="errors", query="x=1"),
                 dict(page="spans", name="Slow", query="minDuration=100&preset=24h"), dict(page="nope", name="a", query=""),
                 dict(page="logs", name="", query=""), dict(page="logs", name="n" * 101, query="search=1"),
                 dict(page="logs", name="Long", query="search=" + "x" * 9000), dict(page="logs", name="Bad", query="search=%zz"), []]:
        ask("POST", "saved-filters", body)
    for path in ["saved-filters?page=logs", "saved-filters?page=spans", "saved-filters", "saved-filters?page=x"]:
        ask("GET", path)
    for body in [dict(name="Renamed"), dict(query="search=z"), {}, dict(name=" "), dict(name=None, query=None)]:
        ask("PUT", "saved-filters/1", body)
    ask("PUT", "saved-filters/99", dict(name="x"))
    ask("PUT", "saved-filters/x", dict(name="x"))
    ask("DELETE", "saved-filters/1")
    ask("DELETE", "saved-filters/1")


def dashboards(ask, project, other, org):
    ask("GET", "dashboards")
    board = ask("POST", "dashboards", dict(name=" Main ", description="d <b>", definition=dict(schemaVersion=1, widgets=[
        widget(), widget("Net", "area_chart", sources=[dict(SOURCE, name="system.network.io", groupBy="device")], unit="By", x=[1.0, 2e30])])))
    number = board["id"]
    for body in [dict(name="main"), dict(name=""), dict(name="n" * 101), dict(name="N", organizationId=99), [], dict(name=5),
                 dict(name="V", definition=dict(schemaVersion=2)), dict(name="W", definition=dict(widgets=[widget(kind="pie")])),
                 dict(name="T", definition=dict(widgets=[widget("")])), dict(name="C", definition=dict(widgets=[dict(title="a", config=[])])),
                 dict(name="E", definition=dict(widgets=[widget(sources=[])])), dict(name="S", definition="x"),
                 dict(name="M", definition=dict(widgets=[widget()] * 101)), dict(name="R", definition=dict(widgets=[
                     widget(kind="rating_bar", sources=[dict(type="promql", query="up")])])),
                 dict(name="Everywhere", applyToProjectIds=[project, other]), dict(name="Nowhere", applyToProjectIds=[]),
                 dict(name="Wrong", applyToProjectIds=["12345678-1234-1234-1234-123456789012"])]:
        ask("POST", "dashboards", body)
    one = f"dashboards/{number}"
    for path in [one, "dashboards/999", "dashboards/x", "dashboards", "dashboards/library", "dashboards/starred", one + "/export",
                 f"dashboards/export?organizationId={org}", "dashboards/export", "dashboards/export?organizationId=99"]:
        ask("GET", path)
    for body in [dict(name="Everywhere"), dict(description=None), {}, dict(name="Main 2", description=""),
                 dict(definition=dict(schemaVersion=3, widgets=[])), dict(name=" ")]:
        ask("PUT", one, body)
    for body in [widget("Third", "single_value"), widget(kind="nope"), dict(widgetType="line_chart"), dict(title="x"),
                 dict(title="Null", widgetType="gauge", config=None), widget("Big", sources=[SOURCE], text="x" * 33000)]:
        ask("POST", one + "/widgets", body)
    ids = [w["id"] for w in ask("GET", one)["widgets"]]
    for w, body in [(ids[0], widget("CPU 2")), (ids[0], {}), (ids[0], dict(title="")), (ids[0], dict(config=dict(sources=[]))),
                    ("w_none", widget("x"))]:
        ask("PUT", f"{one}/widgets/{w}", body)
    for order in [ids[::-1], ids[:1], [], ids[:-1] + ["w_none"], ids[:1] * len(ids)]:
        ask("PUT", one + "/widgets/reorder", dict(widgetIds=order))
    for w, body in [(ids[0], dict(starred=True)), (ids[1], dict(isStarred=True)), (ids[1], dict(starred=True)), (ids[2], {}),
                    ("w_none", dict(starred=True)), (ids[2], None)]:
        ask("PUT", f"{one}/widgets/{w}/star", body)
    starred = ask("GET", "dashboards/starred")
    rows = [r["id"] for r in (starred if isinstance(starred, list) else next((v for v in starred.values() if isinstance(v, list)), []))
            if isinstance(r, dict) and "id" in r]
    for body in [dict(ids=rows[::-1]), dict(ids=[]), dict(ids=[99]), dict(ids=rows + rows[:1])]:
        ask("PUT", "starred-widgets/reorder", body)
    for row in [*rows[:1], 99, "x"]:
        for body in [dict(colSpan=2, size="md"), dict(colSpan=9, size="md"), dict(colSpan=1, size="huge"), {}]:
            ask("PUT", f"starred-widgets/{row}", body)
    ask("GET", "dashboards/starred")
    ask("GET", one)
    for body in [dict(projectIds=[project, other]), dict(projectIds=[project]), dict(projectIds=["x"]), {}, dict(projectIds=[]),
                 dict(projectIds=[project])]:
        ask("PUT", one + "/apply", body)
        ask("GET", one)
    for body in [{}, dict(name="Copy", applyToProjectIds=[other]), dict(name="Copy"), dict(organizationId=99), dict(name="n" * 101)]:
        ask("POST", one + "/copy", body)
    ids = [d["id"] for d in ask("GET", "dashboards")["dashboards"]]
    for order in [ids[::-1], ids[:1], [], ids + [99]]:
        ask("PUT", "dashboards/reorder", dict(dashboardIds=order))
    ask("GET", "dashboards")
    exported = ask("GET", one + "/export")
    bundle = ask("GET", f"dashboards/export?organizationId={org}")
    for body in [dict(data=exported), dict(data=exported, mode="create"), dict(data=bundle, mode="upsert"), dict(data=bundle, mode="x"),
                 dict(data=[]), dict(data=dict(name="Thin")), dict(data=dict(schemaVersion=9, name="New", widgets=[])), {},
                 dict(data=dict(schemaVersion=1, name="Main 2", widgets=[widget("Replaced")]), mode="upsert", applyToProjectIds=[other]),
                 dict(data=dict(dashboards=[dict(name="Same"), dict(name="same")]))]:
        ask("POST", "dashboards/import", body)
    ask("GET", "dashboards/library")
    for path in ["dashboard-templates", "dashboard-templates?search=GO", "dashboard-templates?category=infrastructure",
                 "dashboard-templates?search=zzz"]:
        ask("GET", path)
    for key, body in [("golang", {}), ("golang", dict(name="Mine")), ("nope", {}), ("golang", dict(applyToProjectIds=[other])),
                      ("golang", dict(organizationId=99)), ("traceway-otel-agent", None)]:
        ask("POST", f"dashboard-templates/{key}/install", body)
    ask("POST", "dashboards/populate-defaults")
    ask("DELETE", f"{one}/apply/{other}")
    ask("DELETE", f"{one}/apply/x")
    return one


def grafana(ask):
    panel = dict(type="timeseries", title="CPU", gridPos=dict(x=0, y=0, w=12, h=8), targets=[dict(refId="A", expr="", legendFormat="{{x}}")])
    for body in [{}, dict(grafana=[]), dict(grafana=dict(title="Empty", panels=[])), dict(grafana=dict(panels=None)),
                 dict(grafana=dict(title="Main 2", panels=[dict(type="text", title="T"), dict(type="row", title="R", panels=[panel]), panel])),
                 dict(grafana=dict(dashboard=dict(title="G", description="x", panels=[dict(panel, datasource=dict(type="mysql"))])))]:
        ask("POST", "dashboards/import/grafana", body)


def embeds(ask, one, project):
    widgets = ask("GET", one)["widgets"]
    view = {"from": iso(NOW - 5400), "to": iso(NOW)}
    signed = {"from": iso(NOW - 5400), "to": iso(NOW), "expiresAt": iso(NOW + 5000)}
    for body in [None, {}, view, dict(view, tagFilters=dict(server_name="web-1")), dict(view, tagFilters={"": "x"}), dict(expiresInDays=91),
                 dict(view, tagFilters=dict(a="")), dict(view, tagFilters={"__name__": "x"}), {"from": view["from"]}, dict(odd=1),
                 dict(expiresInDays=0), dict(expiresInDays=3), signed, dict(signed, expiresInDays=1), dict(expiresAt=iso(NOW - 5)), [],
                 dict(view, tagFilters={f"k{i}": "v" for i in range(21)}), {"from": view["to"], "to": view["from"]},
                 dict(view, tagFilters=dict(a="x" * 3000))]:
        link = ask("POST", one + "/embed-token", body)
        if not isinstance(link, dict) or "token" not in link:
            continue
        base = "embedded-dashboards/" + re.search(r"dashboard=([0-9a-f-]{36})", link["embedPath"])[1]
        fixed = body and "from" in body
        for query in ["", "?theme=dark", "?timeframe=1h", "?timeframe=9y"]:
            answer = ask("GET", base + query, token=link["token"])
            if fixed and not query:
                for w in widgets:
                    ask("GET", f"{base}/widgets/{w['id']}", token=(answer or {}).get("widgetToken") or link["token"])
        ask("GET", base + "/widgets/w_none", token=link["token"])
        ask("GET", base, token=link["token"][:-3] + "abc")
        ask("GET", base.replace(base[-4:], "0000"), token=link["token"])
        ask("GET", base, token="")


def objectives(ask):
    kinds = [("endpoint", dict(endpoint="", good="availability"), {}), ("endpoint", dict(endpoint="", good="latency", latencyThresholdMs=40), {}),
             ("task", dict(taskName=""), {}), ("task", dict(taskName="nope"), {}), ("session", {}, {}), ("span", dict(serviceName="", name="", kind=2, good="latency", latencyThresholdMs=20), {}),
             ("metric", dict(metricName="system.cpu.utilization", aggregation="avg", operator="lt", threshold=0.5), dict(bucketMinutes=5)),
             ("metric", dict(metricName="rpc.duration", aggregation="p95", operator="lt", threshold=50, missingIsBad=True), dict(bucketMinutes=15)),
             ("metric", dict(metricName="jobs.done", aggregation="median", operator="lt", threshold=1), {}), ("monitor", dict(checkIds=[1]), {}), ("metric", dict(metricName="rpc.duration", aggregation="distribution", operator="lte", threshold=10), {}),
             ("nope", {}, {}), ("endpoint", dict(endpoint="x", good="odd"), {}), ("endpoint", [], {}), ("metric", {}, dict(bucketMinutes=7))]
    base = dict(name="Objective", targetPercent=99, windowDays=7)
    for kind, config, extra in kinds:
        ask("POST", "slos/preview", dict(sliKind=kind, sliConfig=config, **extra))
        made = ask("POST", "slos", dict(base, sliKind=kind, sliConfig=config, **extra))
        if isinstance(made, dict) and "id" in made:
            time.sleep(.3)  # The worker scores a new objective at once; the answer to the update shows whether it has.
            ask("PUT", f"slos/{made['id']}", dict(base, name="Changed", sliKind=kind, sliConfig=config, targetPercent=95.5, **extra))
    good = dict(base, sliKind="endpoint", sliConfig=dict(endpoint="", good="availability"))
    for change in [dict(name=""), dict(name="n" * 300), dict(targetPercent=100), dict(targetPercent=0), dict(windowDays=8), dict(enabled=False),
                   dict(description="d" * 5000), dict(bucketMinutes=5), dict(targetPercent="x")]:
        ask("POST", "slos", {**good, **change})
    ask("POST", "slos", [])
    for _ in range(80):
        rows = ask("GET", "slos", quiet=True)
        rows = rows if isinstance(rows, list) else next(v for v in rows.values() if isinstance(v, list))
        if all(r.get("computedAt") or not r["enabled"] for r in rows):
            break
        time.sleep(.25)
    ask("GET", "slos")
    ask("GET", "slos/breached-count")
    span = dict(fromDate=iso(NOW - 7200), toDate=iso(NOW - 120))
    for row in rows:
        ask("GET", f"slos/{row['id']}")
        for minutes in (0, 1, 60):
            ask("POST", f"slos/{row['id']}/series", dict(span, intervalMinutes=minutes))
    for body in [{}, dict(fromDate="x", toDate="y"), dict(fromDate=iso(NOW - 92 * 86400), toDate=iso(NOW)), dict(fromDate=iso(NOW), toDate=iso(AT))]:
        ask("POST", f"slos/{rows[0]['id']}/series", body)
    for path in ["slos/999", "slos/x"]:
        ask("GET", path)
        ask("PUT", path, good)
        ask("DELETE", path)
    ask("DELETE", f"slos/{rows[0]['id']}")
    ask("GET", f"slos/{rows[0]['id']}")


class Run:
    """The answers of one server, in the order of the requests."""
    def __init__(self, client):
        self.client, self.seen, self.answers = client, {}, []

    def ask(self, method, path, body=None, *, token=None, quiet=False):
        c = self.client
        full = path if token is not None else path + ("&" if "?" in path else "?") + "projectId=" + c.project
        headers = {"Content-Type": "application/json"}
        if token != "":
            headers["Authorization"] = "Bearer " + (token or c.token)
        c.conn.request(method, "/api/" + full, None if body is None else json.dumps(body).encode(), headers)
        answer = c.conn.getresponse()
        raw, kind = answer.read(), answer.getheader("Content-Type", "")
        if not quiet:
            text = MADE_UP.sub(self.ordinal, raw.decode())
            value = json.loads(text, object_pairs_hook=self.fields) if "json" in kind and raw else text
            self.answers.append((method, MADE_UP.sub(self.ordinal, path), MADE_UP.sub(self.ordinal, json.dumps(body)), answer.status, kind, value))
        return json.loads(raw) if "json" in kind and raw else None

    def ordinal(self, match):
        return self.seen.setdefault(match[0], f"<{'token' if match[0][0] == 'e' else 'widget'} {len(self.seen)}>")

    @staticmethod
    def fields(pairs):
        return Fields([(k, f"<{type(v).__name__}>" if k in CLOCK and v is not None else v) for k, v in pairs])


def main():
    secret = secrets.token_hex(32)
    runs = []
    with tempfile.TemporaryDirectory() as root:
        stored = Path(root, "stored")
        stored.mkdir()
        with serve(os.environ["REFERENCE"], stored, secret) as c:
            bundle = c.register()
            org = bundle["organizations"][0]["id"]
            other, web = [c.call("POST", "projects", dict(name=n, framework=f), status=201, scoped=True)
                          for n, f in (("Billing", "opentelemetry"), ("Web", "react"))]
            seed(c, other, web)
            c.call("POST", "otel/v1/metrics", distributions(), token=c.ingest)
            time.sleep(2)
            token, project = c.token, c.project
        for name in ("REFERENCE", "SERVER"):
            copy = Path(root, name)
            shutil.copytree(stored, copy)
            with serve(os.environ[name], copy, secret) as c:
                c.token, c.project = token, project
                run = Run(c)
                runs.append(run)
                metric_reads(run.ask)
                saved_filters(run.ask)
                one = dashboards(run.ask, project, other["id"], org)
                grafana(run.ask)
                if not os.getenv("WITHOUT_QUERIES"):
                    query_sources(run.ask, one)
                embeds(run.ask, one, project)
                objectives(run.ask)
                run.ask("DELETE", one)
                run.ask("GET", one)
                c.project = web["id"]
                metric_reads(run.ask)
                run.ask("GET", "dashboards")
    wrong = 0
    counts = {}
    for a, b in itertools.zip_longest(runs[0].answers, runs[1].answers):
        if a is None or b is None or a[:3] != b[:3]:
            print("the servers were asked different things from here on:", a and a[:3], b and b[:3])
            wrong += 1
            break
        statuses = counts.setdefault(f"{a[0]} {re.sub(PARAMETER, ':id', a[1].split('?')[0])}", {})
        statuses[a[3]] = statuses.get(a[3], 0) + 1
        found = list(differences(a[5], b[5]))
        if a[3:5] != b[3:5]:
            found.insert(0, f"status {a[3:5]} / {b[3:5]}")
        if found:
            wrong += 1
            print(a[0], a[1], a[2][:300])
            for line in found[:int(os.getenv("DIFFERENCES", "6"))]:
                print("   ", line)
    for path, statuses in counts.items():
        print(f"{path}: {statuses}")
    print(f"{sum(sum(s.values()) for s in counts.values())} requests compared, {wrong} differ")
    return wrong > 0


if __name__ == "__main__":
    sys.exit(main())
