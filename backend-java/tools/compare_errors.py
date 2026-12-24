#!/usr/bin/env python3
"""Compares what two servers report to self-monitoring when their store fails, for dashboards, metrics, saved filters and SLOs.

Self-monitoring groups issues by these texts. Both servers start from the same database files. One table after another is
renamed away, every route is called, and the error each request reported is compared, as are the errors reported outside one.

    REFERENCE=/path/to/traceway-go SERVER=backend-java/bin/traceway-java python3 backend-java/tools/compare_errors.py
"""
from collections import Counter
from contextlib import closing
import os
from pathlib import Path
import re
import secrets
import shutil
import sqlite3
import sys
import tempfile
import time

from compare_dashboards import SOURCE, distributions, widget
from compare_reads import NOW
from otlp_sink import Sink, attrs
from server import iso, serve

MAIN = ["dashboards", "project_dashboards", "starred_dashboard_widgets", "dashboard_templates", "saved_filters", "slos",
        "metric_registry", "notification_rules", "projects", "organization_users", "organizations"]
TELEMETRY = ["metric_points", "metric_histograms", "metric_exemplars", "slo_buckets", "endpoints_v2", "exceptions_v2",
             "log_records", "spans_v2"]
RANGE = {"from": iso(NOW - 3600), "to": iso(NOW)}
SLO = dict(name="Up", targetPercent=99, windowDays=7, sliKind="endpoint", sliConfig=dict(endpoint="", good="availability"))


def requests(ids, unique):
    """Reads first: a write that succeeds must not change what the next table's requests find."""
    one, wid, star, slo, saved, org, project = (ids[k] for k in ("dashboard", "widget", "star", "slo", "filter", "org", "project"))
    text = dict(name=f"n{unique}")
    metrics = lambda item, **more: ("POST", "metrics/query", dict(RANGE, queries=[item], **more))
    yield from (("GET", path, None) for path in (
        "dashboards", "dashboards/library", f"dashboards/{one}", "dashboards/starred", f"dashboards/{one}/export",
        f"dashboards/export?organizationId={org}", "dashboard-templates", "metrics/application", "metrics/server", "metrics/stats",
        "metrics/discover", "metrics/discover/instances", "metrics/discover/tags?name=rpc.duration&key=route",
        f"metrics/discover/org?organizationId={org}", "saved-filters?page=logs", "slos", f"slos/{slo}", "slos/breached-count"))
    yield metrics(SOURCE)
    yield metrics(SOURCE, wholeRange=True)
    yield metrics(dict(name="rpc.duration", aggregation="p95"))
    for kind, query in ("promql", 'sum by ("a") (system_cpu_utilization)'), ("logql", 'sum(count_over_time({service_name=~".+"}[5m]))'), (
            "traceql", "{} | rate()"):
        yield metrics(dict(type=kind, query=query))
    yield "POST", "metrics/exemplars", dict(RANGE, name="rpc.duration")
    yield "POST", f"slos/{slo}/series", dict(fromDate=RANGE["from"], toDate=RANGE["to"])
    for kind, config in [("endpoint", SLO["sliConfig"]), ("metric", dict(name="rpc.duration", aggregation="p95", operator="lt", threshold=1)),
                         ("metric", dict(type="promql", query="vector(1)", operator="lt", threshold=1))]:
        yield "POST", "slos/preview", dict(sliKind=kind, sliConfig=config, bucketMinutes=5)
    yield "PUT", "metrics/registry", dict(name="rpc.duration", description="d")
    yield "POST", f"dashboards/{one}/embed-token", {}
    yield "GET-EMBED", "", None
    yield "GET-EMBED", f"/widgets/{wid}", None
    yield "PUT", f"dashboards/{one}/widgets/{wid}/star", {}
    yield "PUT", f"dashboards/{one}/widgets/{wid}/star", {}
    yield "PUT", "starred-widgets/reorder", dict(ids=[star])
    yield "PUT", f"starred-widgets/{star}", dict(colSpan=2, size="lg")
    yield "PUT", f"dashboards/{one}", dict(description=f"d{unique}")
    yield "PUT", f"dashboards/{one}", text
    yield "PUT", f"dashboards/{one}/widgets/{wid}", widget("CPU")
    yield "PUT", f"dashboards/{one}/widgets/reorder", dict(widgetIds=ids["widgets"])
    yield "PUT", f"dashboards/{one}/apply", dict(projectIds=[project])
    yield "PUT", "dashboards/reorder", dict(dashboardIds=ids["order"])
    yield "PUT", f"saved-filters/{saved}", dict(query="search=x")
    yield "PUT", f"saved-filters/{saved}", text
    yield "PUT", f"slos/{slo}", dict(SLO, name=f"n{unique}")
    yield "PUT", f"slos/{slo}", dict(SLO, sliKind="task", sliConfig={})
    yield "PUT", f"slos/{slo}", SLO
    yield "POST", "dashboards/populate-defaults", {}
    for path, body in [("dashboards", dict(text, definition=dict(schemaVersion=1, widgets=[widget()]))),
                       ("dashboard-templates/traceway-otel-agent/install", {}), ("dashboards/import/grafana", dict(
                           grafana=dict(title="G", panels=[dict(type="timeseries", title="t", targets=[dict(expr="up")])]))),
                       ("dashboards/import", dict(data=dict(schemaVersion=1, name=f"i{unique}", widgets=[widget()]))),
                       ("saved-filters", dict(page="logs", name=f"s{unique}", query="search=a")),
                       ("slos", dict(SLO, name=f"s{unique}")), ("projects", dict(name=f"p{unique}", framework="react"))]:
        yield "POST", path, body
    yield "POST", "dashboards/import", dict(mode="upsert", data=dict(schemaVersion=1, name="Board", widgets=[widget()]))
    yield "POST", f"dashboards/{one}/copy", {}
    # What deletes comes last and only fails here: each targets a row made for it.
    yield "DELETE", f"dashboards/{ids['spare']}/widgets/{ids['spareWidget']}", None
    yield "DELETE", f"dashboards/{ids['spare']}/apply/{project}", None
    yield "DELETE", f"dashboards/{ids['spare']}", None
    yield "DELETE", f"saved-filters/{ids['spareFilter']}", None
    yield "DELETE", f"slos/{ids['spareSlo']}", None


def rename(directory, table, telemetry, away):
    with closing(sqlite3.connect(directory / ("traceway_telemetry.db" if telemetry else "traceway.db"), timeout=20)) as db:
        db.execute("PRAGMA legacy_alter_table=ON")
        if not db.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?",
                          [table if away else table + "_gone"]).fetchone():
            return False
        db.execute(f"ALTER TABLE {table} RENAME TO {table}_gone" if away else f"ALTER TABLE {table}_gone RENAME TO {table}")
        db.commit()
    return True


def prepare(c, unique):
    """What the deleting requests take away, and the state the writes start from."""
    def board(name):
        made = c.call("POST", "dashboards", dict(name=name, definition=dict(schemaVersion=1, widgets=[widget("A"), widget("B")])),
                      status=201, scoped=True)
        return made["id"], [w["id"] for w in c.call("GET", f"dashboards/{made['id']}", scoped=True)["widgets"]]
    ids = dict(org=c.org, project=c.project)
    ids["dashboard"], ids["widgets"] = board("Board" if unique == 0 else f"Board {unique}")
    ids["widget"] = ids["widgets"][1]
    ids["spare"], spare = board(f"Spare {unique}")
    ids["spareWidget"] = spare[0]
    c.call("PUT", f"dashboards/{ids['dashboard']}/widgets/{ids['widgets'][0]}/star", {}, scoped=True)
    c.call("PUT", f"dashboards/{ids['spare']}/widgets/{spare[1]}/star", {}, scoped=True)
    ids["star"] = c.call("GET", "dashboards/starred", scoped=True)[0]["id"]
    ids["order"] = [d["id"] for d in c.call("GET", "dashboards", scoped=True)["dashboards"]][::-1]
    for key, name in ("filter", "f"), ("spareFilter", "g"):
        ids[key] = c.call("POST", "saved-filters", dict(page="spans", name=f"{name}{unique}", query="name=a"), status=201,
                          scoped=True)["id"]
    for key, name in ("slo", "f"), ("spareSlo", "g"):
        ids[key] = c.call("POST", "slos", dict(SLO, name=f"{name}{unique}"), status=201, scoped=True)["id"]
    ids["token"] = c.call("POST", f"dashboards/{ids['dashboard']}/embed-token", {}, status=201, scoped=True)
    return ids


def ask(c, method, path, body, trace, ids):
    headers = {"traceparent": f"00-{trace}-{'e' * 16}-01"}
    token = None
    if method == "GET-EMBED":
        method, path, token = "GET", f"embedded-dashboards/{ids['token']['dashboardUuid']}{path}", ids["token"]["token"]
    try:
        c.call(method, path, body, status=0, token=token, scoped=token is None, headers=headers)
    except AssertionError as answer:
        return int(re.search(r"expected 0, got (\d+)", str(answer)).group(1))


def run(binary, directory, secret, stored):
    sink = Sink()
    asked, outside = [], {}
    settings = {"MONITORING_TRACEWAY_URL": f"tok-123@127.0.0.1:{sink.port}", "SLO_POLL_SECONDS": "3600"}
    with serve(binary, directory, secret, settings=settings) as c:
        c.token, c.project, c.org = stored
        for number, table in enumerate(MAIN + TELEMETRY):
            ids = prepare(c, number)
            time.sleep(1)
            if not rename(directory, table, table in TELEMETRY, True):
                print("no table", table)
                continue
            began = time.time()
            for method, path, body in requests(ids, number):
                trace = secrets.token_hex(16)
                asked.append((table, method, path, trace, ask(c, method, path, body, trace, ids)))
            time.sleep(1)
            rename(directory, table, table in TELEMETRY, False)
            outside[table] = (began, time.time())
        time.sleep(3)
    sink.close()
    reported, alone = {}, {table: Counter() for table in outside}
    traces = {trace for *_, trace, _ in asked}
    for _, _, span in sink.spans:
        for event in span.get("events", []):
            if event["name"] != "exception":
                continue
            message = attrs(event["attributes"])["exception.message"]
            if span["traceId"] in traces:
                reported.setdefault(span["traceId"], []).append(message)
                continue
            for table, (start, end) in outside.items():
                if start <= int(event["timeUnixNano"]) / 1e9 <= end:
                    alone[table][re.sub(r"[0-9a-f-]{36}|\d+", "N", message)] += 1
    return [(table, method, re.sub(r"\d+|w_\w+", ":id", path), status, reported.get(trace, [])) for table, method, path, trace, status
            in asked], alone


def main():
    secret = secrets.token_hex(32)
    results = []
    with tempfile.TemporaryDirectory() as root:
        seeded = Path(root, "seeded")
        seeded.mkdir()
        with serve(os.environ["REFERENCE"], seeded, secret) as c:
            stored = c.register()
            c.call("POST", "otel/v1/metrics", distributions(), token=c.ingest)
            stored = c.token, c.project, stored["organizations"][0]["id"]
            time.sleep(2)
        for name in ("REFERENCE", "SERVER"):
            copy = Path(root, name)
            shutil.copytree(seeded, copy)
            results.append(run(os.environ[name], copy, secret, stored))
    wrong = failed = 0
    for a, b in zip(results[0][0], results[1][0]):
        failed += bool(a[4])
        if a != b:
            wrong += 1
            print(f"without {a[0]}: {a[1]} {a[2]}\n    {a[3]} {a[4]}\n    {b[3]} {b[4]}")
    for table, messages in results[0][1].items():
        if messages.keys() != results[1][1][table].keys():
            wrong += 1
            print(f"without {table}, outside a request:\n    {dict(messages)}\n    {dict(results[1][1][table])}")
    print(f"{len(results[0][0])} requests, {failed} reported an error, {wrong} differences")
    return wrong > 0


if __name__ == "__main__":
    sys.exit(main())
