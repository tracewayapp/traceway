"""Startup data migrations on a database written by an older release (src/backfill)."""

import json
import os
import secrets
import sqlite3
import tempfile
import time
import unittest
from contextlib import closing
from pathlib import Path

from parity_ops_moveover import DATABASES, postgres
from server import serve

BROKEN_FILESYSTEM = [{"type": "metric", "name": "system.filesystem.utilization", "aggregation": "max",
                      "tagFilters": {"state": "used"}, "groupBy": "server_name", "label": "Used"}]
ORIGINAL_WEB = [
    ("Largest Contentful Paint (ms)", "line_chart", [{"aggregation": "avg", "label": "Average", "name": "browser.web_vital.lcp", "type": "metric"}, {"aggregation": "max", "label": "Slowest", "name": "browser.web_vital.lcp", "type": "metric"}]),
    ("Interaction to Next Paint (ms)", "line_chart", [{"aggregation": "avg", "label": "Average", "name": "browser.web_vital.inp", "type": "metric"}, {"aggregation": "max", "label": "Slowest", "name": "browser.web_vital.inp", "type": "metric"}]),
    ("Cumulative Layout Shift", "line_chart", [{"aggregation": "avg", "label": "Average", "name": "browser.web_vital.cls", "type": "metric"}, {"aggregation": "max", "label": "Worst", "name": "browser.web_vital.cls", "type": "metric"}]),
    ("First Contentful Paint (ms)", "line_chart", [{"aggregation": "avg", "label": "Average", "name": "browser.web_vital.fcp", "type": "metric"}]),
    ("Time to First Byte (ms)", "line_chart", [{"aggregation": "avg", "label": "Average", "name": "browser.web_vital.ttfb", "type": "metric"}]),
    ("Poor LCP Page Views", "bar_chart", [{"aggregation": "count", "label": "Poor", "name": "browser.web_vital.lcp", "tagFilters": {"rating": "poor"}, "type": "metric"}]),
    ("LCP by Browser (ms)", "line_chart", [{"aggregation": "avg", "groupBy": "browser.name", "name": "browser.web_vital.lcp", "type": "metric"}]),
    ("Route Change Duration (ms)", "line_chart", [{"aggregation": "avg", "label": "Average", "name": "browser.route_timing.duration", "type": "metric"}, {"aggregation": "max", "label": "Slowest", "name": "browser.route_timing.duration", "type": "metric"}]),
    ("Route Change Duration by Page (ms)", "line_chart", [{"aggregation": "avg", "groupBy": "url.path", "name": "browser.route_timing.duration", "type": "metric"}]),
    ("Long Tasks", "bar_chart", [{"aggregation": "count", "label": "Blocks of 50 ms or more", "name": "browser.long_task.duration", "type": "metric"}]),
    ("Longest Main-Thread Block (ms)", "line_chart", [{"aggregation": "max", "label": "Longest", "name": "browser.long_task.duration", "type": "metric"}]),
    ("Long Tasks by Page", "bar_chart", [{"aggregation": "count", "groupBy": "url.path", "name": "browser.long_task.duration", "type": "metric"}]),
    ("Page Load (ms)", "line_chart", [{"aggregation": "avg", "label": "Load event", "name": "browser.page_load.duration", "type": "metric"}, {"aggregation": "avg", "label": "DOM content loaded", "name": "browser.page_load.dom_content_loaded", "type": "metric"}]),
]
STAMP = "2024-01-15 10:30:00"


class Backfill(unittest.TestCase):
    def setUp(self):
        self.directory = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.key = secrets.token_hex(32)
        self.binary = os.environ["SERVER"]

    def server(self):
        return serve(self.binary, self.directory, self.key)

    def db(self):
        return closing(sqlite3.connect(self.directory / "traceway.db"))

    def board(self, c, project, id):
        return c.call("GET", f"dashboards/{id}?projectId={project}")

    def boards(self, c, project):
        return c.call("GET", f"dashboards?projectId={project}")["dashboards"]

    def template(self, key):
        with self.db() as db:
            return json.loads(db.execute("SELECT CAST(definition AS TEXT) FROM dashboard_templates WHERE key=?", [key]).fetchone()[0])["widgets"]

    def test_upgraded_database(self):
        with self.server() as c:
            c.register()
            token, api = c.token, c.project
            web = c.call("POST", "projects", {"name": "Browser", "framework": "react"}, scoped=True, status=201)["id"]
        projects = sorted([(api, "Orders"), (web, "Browser")])

        with self.db() as db, db:
            org = db.execute("SELECT organization_id FROM projects WHERE id=?", [api]).fetchone()[0]
            for table in ["starred_dashboard_widgets", "project_dashboards", "dashboards", "backfill_runs"]:
                db.execute(f"DELETE FROM {table}")
            groups = {}
            for project, _ in projects:
                for name, default in [("Main", 1), ("Extra", 0)]:
                    groups[project, name] = db.execute(
                        "INSERT INTO widget_groups(project_id,name,description,is_default,created_at,updated_at) VALUES(?,?,?,?,?,?)",
                        [project, name, "old " + name, default, STAMP, STAMP]).lastrowid
            first = groups[projects[0][0], "Main"]
            widgets = []
            for position, title in enumerate(["Second", "First"][::-1]):
                widgets.append(db.execute(
                    "INSERT INTO widget_group_widgets(widget_group_id,title,widget_type,config,position,created_at,updated_at) VALUES(?,?,?,?,?,?,?)",
                    [first, title, "line_chart", json.dumps({"sources": [{"name": title.lower()}]}), position, STAMP, STAMP]).lastrowid)
            db.execute("INSERT INTO widget_group_widgets(widget_group_id,title,widget_type,config,position,created_at,updated_at) VALUES(?,?,?,'',0,?,?)",
                       [groups[projects[0][0], "Extra"], "Empty", "stat", STAMP, STAMP])
            db.execute("INSERT INTO starred_widgets(widget_id,position,col_span,size,created_at) VALUES(?,?,?,?,?)",
                       [widgets[1], 3, 2, "lg", STAMP])
            db.execute("INSERT INTO source_maps(project_id,version,file_name,storage_key,file_size,uploaded_at) VALUES(?,?,?,?,?,?)",
                       [web, "v1", "assets/app.js.map", f"sourcemaps/{web}/v1/app.js.map", 3, "2024-01-01 00:00:00"])
            db.execute("INSERT INTO source_maps(project_id,version,file_name,storage_key,file_size,uploaded_at) VALUES(?,?,?,?,?,?)",
                       [web, "v2", "assets/app.js.map", f"sourcemaps/{web}/v2/app.js.map", 3, "2024-02-01 00:00:00"])
        for version, body in [("v1", "OLD"), ("v2", "NEW")]:
            path = self.directory / "storage" / "sourcemaps" / web / version / "app.js.map"
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(body)

        with self.server() as c:
            c.token = token
            summary = {}
            for project, project_name in projects:
                listed = self.boards(c, project)
                summary[project] = [(b["name"], b["description"], b["templateKey"]) for b in listed]
                main = self.board(c, project, listed[0]["id"])
                if project == projects[0][0]:
                    self.assertEqual([w["title"] for w in main["widgets"]], ["First", "Second"])
                    self.assertEqual(main["widgets"][0]["config"], {"sources": [{"name": "first"}]})
                    self.assertTrue(all(w["id"].startswith("w_") and len(w["id"]) == 10 for w in main["widgets"]))
                    self.assertTrue(main["createdAt"].startswith("2024-01-15T10:30:00"))
                    extra = self.board(c, project, listed[1]["id"])
                    self.assertEqual(extra["widgets"][0]["config"], {})
                    starred = c.call("GET", f"dashboards/starred?projectId={project}")
                    self.assertEqual([(s["widgetId"], s["homePosition"], s["homeColSpan"], s["homeSize"]) for s in starred],
                                     [(main["widgets"][1]["id"], 3, 2, "lg")])
            second = projects[1][1]
            web_entry = ("Web Performance", self.web_description(), "browser-performance")
            for index, (project, _) in enumerate(projects):
                suffix = f" ({second})" if index else ""
                expected = [(f"Main{suffix}", "old Main", None), (f"Extra{suffix}", "old Extra", None)]
                self.assertEqual(summary[project], expected + ([web_entry] if project == web else []))
            for _ in range(100):
                flat = self.directory / "storage" / "sourcemaps" / web / "app.js.map"
                if flat.exists():
                    break
                time.sleep(0.05)
            self.assertEqual(flat.read_text(), "NEW")
            web_boards = len(self.boards(c, web))

        with self.db() as db:
            self.assertEqual(db.execute("SELECT COUNT(*) FROM source_map_flatten_migrations WHERE project_id=?", [web]).fetchone()[0], 1)
            markers = {r[0] for r in db.execute("SELECT name FROM backfill_runs")}
        self.assertTrue({"dashboards", "otel-agent-dashboard-sources-v2", "otel-agent-filesystem-utilization-v1",
                         "browser-project-default-dashboards-v2.1", "browser-performance-dashboard-percentiles"} <= markers)

        agent = self.template("traceway-otel-agent")
        current_web = self.template("browser-performance")
        fs = next(w for w in agent if w["config"].get("sources", [{}])[0].get("name") == "system.filesystem.utilization")
        upgradable = next(w for w in agent if w["config"].get("sources") and w is not fs
                          and w["config"]["sources"] != [{"type": "metric", "name": w["config"]["sources"][0]["name"]}])
        name = upgradable["config"]["sources"][0]["name"]
        old_agent = [
            {"id": "w_a", "title": "Old", "widgetType": "line_chart", "config": {"sources": [{"type": "metric", "name": name}], "unit": "%"}},
            {"id": "w_b", "title": "Avg", "widgetType": "line_chart", "config": {"sources": [{"type": "metric", "name": name, "aggregation": "avg"}]}},
            {"id": "w_c", "title": "Edited", "widgetType": "line_chart", "config": {"sources": [{"type": "metric", "name": name, "label": "mine"}]}},
            {"id": "w_d", "title": "Disk", "widgetType": "line_chart", "config": {"sources": BROKEN_FILESYSTEM}},
        ]
        untouched = [{"id": f"w_{i}", "title": t, "widgetType": k, "config": {"sources": s}} for i, (t, k, s) in enumerate(ORIGINAL_WEB)]
        edited = [untouched[0], untouched[5], {"id": "w_mine", "title": "Mine", "widgetType": "line_chart", "config": {}}]
        with self.db() as db, db:
            db.execute("DELETE FROM backfill_runs WHERE name<>'dashboards'")
            ids = {}
            for title, key, widgets in [("Agent", "traceway-otel-agent", old_agent), ("Web A", "browser-performance", untouched),
                                        ("Web B", "browser-performance", edited)]:
                ids[title] = db.execute(
                    "INSERT INTO dashboards(organization_id,name,description,definition,template_key,created_at,updated_at) VALUES(?,?,'',?,?,?,?)",
                    [org, title, json.dumps({"schemaVersion": 1, "widgets": widgets}), key, STAMP, STAMP]).lastrowid
                db.execute("INSERT INTO project_dashboards(project_id,dashboard_id,position,created_at) VALUES(?,?,10,?)", [api, ids[title], STAMP])

        with self.server() as c:
            c.token = token
            got = self.board(c, api, ids["Agent"])["widgets"]
            self.assertEqual(got[0]["config"], {"sources": upgradable["config"]["sources"], "unit": "%"})
            self.assertEqual(got[1]["config"]["sources"], upgradable["config"]["sources"])
            self.assertEqual(got[2]["config"], old_agent[2]["config"])
            self.assertEqual(got[3]["config"]["sources"], fs["config"]["sources"])

            got = self.board(c, api, ids["Web A"])["widgets"]
            self.assertEqual([(w["title"], w["widgetType"], w["config"]) for w in got],
                             [(w["title"], w["widgetType"], w["config"]) for w in current_web])
            by_title = {w["title"]: w["id"] for w in got}
            self.assertEqual(by_title["Largest Contentful Paint"], "w_0")
            self.assertEqual(by_title["LCP Ratings"], "w_5")

            got = self.board(c, api, ids["Web B"])["widgets"]
            replaced = {w["title"]: w for w in current_web}
            self.assertEqual([(w["id"], w["title"]) for w in got], [("w_0", "Largest Contentful Paint"), ("w_5", "LCP Ratings"), ("w_mine", "Mine")])
            self.assertEqual(got[1]["config"], replaced["LCP Ratings"]["config"])
            self.assertEqual(got[2]["config"], {})
            self.assertEqual(len(self.boards(c, web)), web_boards)

    def web_description(self):
        with self.db() as db:
            return db.execute("SELECT description FROM dashboard_templates WHERE key='browser-performance'").fetchone()[0]


@unittest.skipUnless(DATABASES.get("DB_TYPE") == "postgres", "needs tests/storage.py")
class BackfillPostgres(unittest.TestCase):
    def test_upgraded_database(self):
        directory, key = Path(self.enterContext(tempfile.TemporaryDirectory())), secrets.token_hex(32)
        with serve(os.environ["SERVER"], directory, key) as c:
            c.register()
            token, project = c.token, c.project
            web = c.call("POST", "projects", {"name": "Browser", "framework": "react"}, scoped=True, status=201)["id"]
        agent = json.dumps({"schemaVersion": 1, "widgets": [
            {"id": "w_d", "title": "Disk", "widgetType": "line_chart", "config": {"sources": BROKEN_FILESYSTEM}}]})
        original = json.dumps({"schemaVersion": 1, "widgets": [
            {"id": f"w_{i}", "title": t, "widgetType": k, "config": {"sources": s}} for i, (t, k, s) in enumerate(ORIGINAL_WEB)]})
        postgres(f"""
            DELETE FROM project_dashboards; DELETE FROM dashboards; DELETE FROM backfill_runs;
            INSERT INTO widget_groups(project_id,name,description,is_default,created_at,updated_at)
                SELECT id,'Main','old',true,'{STAMP}','{STAMP}' FROM projects;
            INSERT INTO widget_group_widgets(widget_group_id,title,widget_type,config,position,created_at,updated_at)
                SELECT id,'First','line_chart','{{"sources": [{{"name": "first"}}]}}',0,'{STAMP}','{STAMP}' FROM widget_groups;
            INSERT INTO starred_widgets(widget_id,position,col_span,size,created_at)
                SELECT id,3,2,'lg','{STAMP}' FROM widget_group_widgets;""")

        def boards(c, project):
            listed = c.call("GET", f"dashboards?projectId={project}")["dashboards"]
            return [c.call("GET", f"dashboards/{b['id']}?projectId={project}") for b in listed]

        with serve(os.environ["SERVER"], directory, key) as c:
            c.token = token
            for id in [project, web]:
                main, *others = boards(c, id)
                self.assertEqual(main["name"].partition(" (")[0], "Main")
                self.assertTrue(main["createdAt"].startswith("2024-01-15T10:30:00"), main["createdAt"])
                self.assertEqual(main["widgets"][0]["config"], {"sources": [{"name": "first"}]})
                star, = c.call("GET", f"dashboards/starred?projectId={id}")
                self.assertEqual((star["widgetId"], star["homePosition"], star["homeColSpan"], star["homeSize"]),
                                 (main["widgets"][0]["id"], 3, 2, "lg"))
                self.assertEqual([b["name"] for b in others], ["Web Performance"] if id == web else [])
        postgres(f"""
            DELETE FROM backfill_runs WHERE name<>'dashboards';
            INSERT INTO dashboards(organization_id,name,description,definition,template_key,created_at,updated_at)
                SELECT organization_id,'Agent','','{agent}','traceway-otel-agent','{STAMP}','{STAMP}'
                FROM projects WHERE id='{project}';
            UPDATE dashboards SET definition='{original}' WHERE template_key='browser-performance';
            INSERT INTO project_dashboards(project_id,dashboard_id,position,created_at)
                SELECT '{project}',id,10,'{STAMP}' FROM dashboards WHERE name='Agent';""")
        with serve(os.environ["SERVER"], directory, key) as c:
            c.token = token
            disk = boards(c, project)[-1]["widgets"][0]
            self.assertEqual(disk["id"], "w_d")
            self.assertNotEqual(disk["config"]["sources"], BROKEN_FILESYSTEM)
            page = {w["title"]: w["id"] for w in boards(c, web)[-1]["widgets"]}
            self.assertEqual((page["Largest Contentful Paint"], page["LCP Ratings"]), ("w_0", "w_5"))


if __name__ == "__main__":
    unittest.main()
