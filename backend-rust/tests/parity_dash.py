"""Dashboards, Grafana import, embeds and SLOs behave like Go main."""
from contextlib import closing
import sqlite3
import time
import unittest

from server import AT, REGISTRATION, fresh, iso

LOGQL = 'sum(count_over_time({service_name="checkout"}[$__auto]))'


def log_batch(service, at):
    return dict(resourceLogs=[dict(resource=dict(attributes=[
        dict(key="service.name", value=dict(stringValue=service))]),
        scopeLogs=[dict(logRecords=[dict(timeUnixNano=str(at * 10**9), severityNumber=17,
                                         body=dict(stringValue="failed"))])])])


def gauge(name, at, value=1.0, attributes=()):
    point = dict(timeUnixNano=str(at * 10**9), asDouble=value,
                 attributes=[dict(key=k, value=dict(stringValue=v)) for k, v in attributes])
    return dict(resourceMetrics=[dict(resource=dict(attributes=[]), scopeMetrics=[dict(
        metrics=[dict(name=name, gauge=dict(dataPoints=[point]))])])])


def widget(source, widget_type="line_chart"):
    return dict(title="W", widgetType=widget_type, config=dict(sources=[source]))


class Dashboards(unittest.TestCase):
    def setUp(self):
        self.c = self.enterContext(fresh())
        bundle = self.c.register()
        self.owner = bundle["user"]["id"]
        self.org = bundle["organizations"][0]["id"]

    def call(self, method, path, body=None, status=200, **kw):
        return self.c.call(method, path, body, scoped=True, status=status, **kw)

    def board(self, name="Board", widgets=()):
        return self.call("POST", "dashboards", dict(
            name=name, definition=dict(schemaVersion=1, widgets=list(widgets))), 201)

    def member(self, role, email="other@example.com"):
        with closing(sqlite3.connect(self.c.directory / "traceway.db")) as db, db:
            user = db.execute("""INSERT INTO users(name,email,password,created_at)
                SELECT 'Other',?,password,? FROM users WHERE id=?""",
                (email, iso(AT), self.owner)).lastrowid
            db.execute("""INSERT INTO organization_users(organization_id,user_id,role,created_at)
                          VALUES(?,?,?,?)""", (self.org, user, role, iso(AT)))
        return user, self.c.call("POST", "login", dict(REGISTRATION, email=email))["token"]

    def project(self, name, framework="opentelemetry"):
        return self.call("POST", "projects", dict(name=name, framework=framework), 201)["id"]

    def test_logql_sources(self):
        self.c.call("POST", "otel/v1/logs", log_batch("checkout", AT), token=self.c.ingest)
        source = dict(type="logql", query=LOGQL)
        created = self.board(widgets=[widget(source)])
        for bad in [dict(type="logql", query='{service_name="checkout"}'),
                    dict(type="logql", query="")]:
            self.call("POST", "dashboards", dict(name="Bad", definition=dict(
                schemaVersion=1, widgets=[widget(bad)])), 422)
        for kind in ["rating_bar", "breakdown_table"]:
            for typ in ["promql", "logql"]:
                q = LOGQL if typ == "logql" else "sum(up)"
                error = self.call("POST", f"dashboards/{created['id']}/widgets",
                                  widget(dict(type=typ, query=q), kind), 422)["error"]
                self.assertIn("metric sources only", error)
        result = self.call("POST", "metrics/query", dict(
            queries=[source], **{"from": iso(AT - 600), "to": iso(AT + 600)}))
        series, = result["results"][0]["series"].values()
        self.assertEqual(sum(p["value"] for p in series), 1)

    def test_embed_ignores_saved_filters_of_query_sources(self):
        self.c.call("POST", "otel/v1/logs", log_batch("checkout", AT), token=self.c.ingest)
        source = dict(type="logql", query=LOGQL, tagFilters={"server_name": "nobody"})
        b = self.board(widgets=[widget(source)])
        link = self.call("POST", f"dashboards/{b['id']}/embed-token",
                         {"from": iso(AT - 1800), "to": iso(AT + 1800)}, 201)
        token, subject = link["token"], link["dashboardUuid"]
        page = self.c.call("GET", f"embedded-dashboards/{subject}", token=token)
        wid = page["widgets"][0]["id"]
        self.assertEqual(page["widgets"][0]["config"]["sources"], [dict(type="logql")])
        data = self.c.call("GET", f"embedded-dashboards/{subject}/widgets/{wid}", token=token)
        result, = data["results"]
        self.assertEqual(result["name"], "LogQL")
        series, = result["series"].values()
        self.assertEqual(sum(p["value"] for p in series), 1)

    def test_widget_update_keeps_config(self):
        source = dict(name="orders", aggregation="avg")
        b = self.board(widgets=[widget(source)])
        wid = self.call("GET", f"dashboards/{b['id']}")["widgets"][0]["id"]
        updated = self.call("PUT", f"dashboards/{b['id']}/widgets/{wid}",
                            dict(title="Renamed", widgetType="bar_chart"))
        self.assertEqual(updated["config"], dict(sources=[source]))
        self.assertEqual(updated["title"], "Renamed")
        self.call("PUT", f"dashboards/{b['id']}/widgets/{wid}",
                  dict(title="Renamed", widgetType="rating_bar"), 200)

    def test_delete_missing_and_foreign(self):
        self.assertEqual(self.call("DELETE", "dashboards/987654"), dict(deleted=True))
        b = self.board()
        _, readonly = self.member("readonly")
        self.call("DELETE", f"dashboards/{b['id']}", token=readonly, status=403)
        with closing(sqlite3.connect(self.c.directory / "traceway.db")) as db, db:
            db.execute("UPDATE dashboards SET organization_id=organization_id+100 WHERE id=?",
                       (b["id"],))
        self.assertEqual(self.call("DELETE", f"dashboards/{b['id']}"), dict(deleted=True))
        self.call("GET", f"dashboards/{b['id']}", status=404)

    def test_copy(self):
        installed = self.call("POST", "dashboard-templates/golang/install",
                              dict(projectIds=[self.c.project]), 201)
        copy = self.call("POST", f"dashboards/{installed['id']}/copy", {}, 201)
        self.assertEqual(copy["templateKey"], "golang")
        self.assertEqual(copy["name"], installed["name"] + " (copy)")
        long = self.call("POST", f"dashboards/{installed['id']}/copy", dict(name="x" * 120), 201)
        self.assertEqual(long["name"], "x" * 100)
        self.call("POST", f"dashboards/{installed['id']}/copy", dict(name="x" * 120), 422)

    def test_apply_checks_changed_projects_only(self):
        other = self.project("Other")
        third = self.project("Third")
        b = self.board()
        self.call("PUT", f"dashboards/{b['id']}/apply", dict(projectIds=[self.c.project, other]))
        user, token = self.member("user")
        roles = f"organizations/{self.org}/members/{user}/project-roles/"
        self.c.call("PUT", roles + self.c.project, dict(role="readonly"))
        self.call("PUT", f"dashboards/{b['id']}/apply",
                  dict(projectIds=[self.c.project, other, third]), token=token)
        self.call("PUT", f"dashboards/{b['id']}/apply",
                  dict(projectIds=[other, third]), token=token, status=403)
        self.call("DELETE", f"dashboards/{b['id']}/apply/{self.c.project}", token=token,
                  status=403)
        self.call("DELETE", f"dashboards/{b['id']}/apply/not-a-uuid", status=400)

    def test_readonly_member_unapplies_with_project_override(self):
        b = self.board()
        user, token = self.member("readonly")
        self.c.call("PUT", f"organizations/{self.org}/members/{user}/project-roles/"
                    + self.c.project, dict(role="user"))
        self.call("DELETE", f"dashboards/{b['id']}/apply/{self.c.project}", token=token)
        self.assertEqual(self.call("GET", f"dashboards/{b['id']}")["appliedProjectIds"], [])

    def test_populate_defaults_without_template(self):
        project = self.project("Legacy", "django")
        self.c.call("POST", f"dashboards/populate-defaults?projectId={project}", {}, status=422)

    def test_grafana_mixed_sources_and_variables(self):
        doc = {
            "title": "Queue and errors",
            "__inputs": [{"type": "datasource", "name": "DS_LOG", "pluginId": "loki"}],
            "templating": {"list": [
                {"type": "query", "name": "svc", "current": {"value": "checkout"}},
                {"type": "query", "name": "env", "current": {"value": ["a.b", "c"]}},
                {"type": "datasource", "name": "prom", "query": "prometheus"}]},
            "panels": [
                {"type": "timeseries", "title": "Checkout", "datasource": {"type": "mixed"},
                 "targets": [
                     {"datasource": {"type": "prometheus"},
                      "expr": "sum(max_over_time(queue_depth[$__interval]))"},
                     {"datasource": "${DS_LOG}",
                      "expr": 'sum(count_over_time({service_name="$svc"}[$__auto]))'}]},
                {"type": "timeseries", "title": "Env", "datasource": "$prom",
                 "targets": [{"expr": 'sum(up{env=~"$env", zone="$zone"})'}]},
                {"type": "stat", "title": "Logs only", "datasource": {"type": "loki"},
                 "targets": [{"expr": '{service_name="api"}'}]},
                {"type": "timeseries", "title": "Elastic", "datasource": {"type": "elasticsearch"},
                 "targets": [{"expr": "x"}]},
                {"type": "stat", "title": "Odd",
                 "targets": [{"expr": "sum by (job) (rate(http_total{code=\"200\"}[5m])) @@"}]},
            ]}
        imported = self.call("POST", "dashboards/import/grafana", dict(grafana=doc), 201)
        warnings = " ".join(imported["warnings"])
        for text in ['Fixed service_name="$svc" at the saved selection',
                     'Fixed env=~"$env"', 'Dropped zone="$zone"',
                     'Skipped a Loki query of panel "Logs only"',
                     'only Prometheus, Loki and Tempo queries can be converted',
                     'Unwrapped a query of panel "Odd" into a metric source']:
            self.assertIn(text, warnings)
        widgets = self.call("GET", f"dashboards/{imported['dashboard']['id']}")["widgets"]
        self.assertEqual([w["title"] for w in widgets], ["Checkout", "Env", "Odd"])
        sources = widgets[0]["config"]["sources"]
        self.assertEqual([s["type"] for s in sources], ["promql", "logql"])
        self.assertEqual(sources[1]["query"],
                         'sum(count_over_time({service_name="checkout"}[$__auto]))')
        self.assertEqual(widgets[1]["config"]["sources"][0]["query"],
                         'sum(up{env=~"a\\\\.b|c"})')
        odd = widgets[2]["config"]["sources"][0]
        self.assertEqual((odd["type"], odd["name"], odd["aggregation"]),
                         ("metric", "http_total", "sum"))


class Objectives(unittest.TestCase):
    def setUp(self):
        self.c = self.enterContext(fresh())
        self.c.register()

    def call(self, method, path, body=None, status=200):
        return self.c.call(method, "slos" + path, body, scoped=True, status=status)

    def config(self, typ, query, **kw):
        return dict(type=typ, query=query, operator="lt", threshold=2, **kw)

    def test_validation(self):
        for typ, query, valid in [
            ("promql", "max(avg_over_time(queue_depth[$__interval]))", True),
            ("logql", 'sum(count_over_time({service_name="api"}[$__auto])) or vector(0)', True),
            ("logql", '{service_name="api"}', False),
            ("promql", "up[5m]", False),
            ("promql", "up @ end()", False),
            ("promql", "up offset -5m", False),
            ("promql", "rate(up[$unknown])", False),
            ("logql", "", False),
            ("sql", "up", False),
        ]:
            with self.subTest(query=query):
                self.call("POST", "/preview", dict(sliKind="metric", bucketMinutes=5,
                                                   sliConfig=self.config(typ, query)),
                          status=200 if valid else 422)
        for extra in [dict(metricName="x"), dict(aggregation="avg"), dict(tags={"a": "b"})]:
            self.call("POST", "/preview", dict(sliKind="metric", bucketMinutes=5,
                      sliConfig=self.config("promql", "up", **extra)), status=422)

    def test_storage_and_preview(self):
        at = (int(time.time()) // 300) * 300 - 60
        self.c.call("POST", "otel/v1/logs", log_batch("checkout", at), token=self.c.ingest)
        self.c.call("POST", "otel/v1/logs", log_batch("unrelated", at), token=self.c.ingest)
        self.c.call("POST", "otel/v1/metrics", gauge("queue_depth", at), token=self.c.ingest)
        for typ, query in [("promql", "sum(max_over_time(queue_depth[$__interval]))"),
                           ("logql", LOGQL)]:
            preview = self.call("POST", "/preview", dict(
                sliKind="metric", bucketMinutes=5, sliConfig=self.config(typ, query)))
            self.assertEqual((preview["good"], preview["total"]), (1, 1), typ)
        cfg = self.config("promql", " vector(1) ")
        slo = self.call("POST", "", dict(name="Q", windowDays=7, targetPercent=99, sliKind="metric",
                                         bucketMinutes=5, sliConfig=dict(cfg, type="promql")), 201)
        self.assertEqual(slo["sliKind"], "metric")
        self.assertEqual(slo["sliConfig"], dict(type="promql", query="vector(1)", tags={},
                                                operator="lt", threshold=2, missingIsBad=False))
        with closing(sqlite3.connect(self.c.directory / "traceway.db")) as db:
            kind, = db.execute("SELECT sli_kind FROM slos WHERE id=?", (slo["id"],)).fetchone()
        self.assertEqual(kind, "metric_query")
        named = dict(metricName="queue", aggregation="avg", operator="gt", threshold=0)
        updated = self.call("PUT", f"/{slo['id']}", dict(name="Q", windowDays=7, targetPercent=99,
                            sliKind="metric", bucketMinutes=5, sliConfig=named))
        self.assertEqual(updated["sliKind"], "metric")
        with closing(sqlite3.connect(self.c.directory / "traceway.db")) as db:
            kind, = db.execute("SELECT sli_kind FROM slos WHERE id=?", (slo["id"],)).fetchone()
        self.assertEqual(kind, "metric")

    def test_worker_scores_query_slices(self):
        at = (int(time.time()) // 300) * 300 - 240
        self.c.call("POST", "otel/v1/logs", log_batch("checkout", at), token=self.c.ingest)
        self.c.call("POST", "otel/v1/metrics", gauge("queue_depth", at, 5), token=self.c.ingest)
        ids = {}
        for typ, query, status in [("logql", LOGQL, "ok"),
                                   ("promql", "max(max_over_time(queue_depth[$__interval]))",
                                    "breached")]:
            ids[typ] = (self.call("POST", "", dict(
                name=typ, windowDays=7, targetPercent=99, sliKind="metric", bucketMinutes=5,
                sliConfig=self.config(typ, query, missingIsBad=True)), 201)["id"], status)
        for typ, (id, status) in ids.items():
            for _ in range(100):
                slo = self.call("GET", f"/{id}")["slo"]
                if slo["status"] != "no_data":
                    break
                time.sleep(.1)
            self.assertEqual((slo["status"], slo["currentSli"]),
                             (status, 100 if status == "ok" else 0), typ)
            buckets = self.call("POST", f"/{id}/series", dict(
                fromDate=iso(at - 600), toDate=iso(at + 600), intervalMinutes=5))["buckets"]
            self.assertEqual(sum(b["total"] for b in buckets), 1)

    def test_counters_must_stay_distinct(self):
        at = int(time.time()) - 90
        def counter(attributes):
            point = dict(timeUnixNano=str(at * 10**9), startTimeUnixNano=str((at - 60) * 10**9),
                         asDouble=30, attributes=attributes)
            return dict(resourceMetrics=[dict(resource=dict(attributes=[]), scopeMetrics=[dict(
                metrics=[dict(name="requests", sum=dict(dataPoints=[point], isMonotonic=True,
                                                        aggregationTemporality=2))])])])
        self.c.call("POST", "otel/v1/metrics", counter([]), token=self.c.ingest)
        body = dict(sliKind="metric", bucketMinutes=1,
                    sliConfig=dict(type="promql", query="requests", operator="lt", threshold=100))
        preview = self.call("POST", "/preview", body)
        self.assertGreater(preview["good"], 0)
        self.assertEqual(preview["good"], preview["total"])
        self.c.call("POST", "otel/v1/metrics",
                    counter([dict(key="node", value=dict(stringValue=""))]), token=self.c.ingest)
        error = self.call("POST", "/preview", body, status=422)["error"]
        self.assertIn("multiple counters map to the same PromQL labels", error)

    def test_query_problems(self):
        multiple = 'vector(1) or label_replace(vector(2), "job", "b", "job", ".*")'
        for query in [multiple]:
            self.call("POST", "/preview", dict(sliKind="metric", bucketMinutes=1,
                      sliConfig=dict(type="promql", query=query, operator="gt", threshold=0)),
                      status=422)


if __name__ == "__main__":
    unittest.main()
