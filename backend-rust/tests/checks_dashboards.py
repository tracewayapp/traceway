"""Route checks: dashboards, widgets, shared dashboards, templates and metric reads."""
import unittest

from checks import MISSING, Checks
from server import AT, iso

SOURCE = dict(name="time")
WIDGET = dict(title="W", widgetType="line_chart", config=dict(sources=[SOURCE]))
GRAFANA = dict(title="G", panels=[dict(type="timeseries", title="P", targets=[dict(expr="up")])])
FAR = 999999
REGEX = dict(promql='label_replace(up, "a", "b", "c", "(")',
             logql='label_replace(count_over_time({service_name="a"}[5m]), "a", "b", "c", "(")')


class Boards(Checks):
    def board(self, name="Board", widgets=(), status=201, **fields):
        return self.ask("POST", "dashboards", dict(
            name=name, definition=dict(schemaVersion=1, widgets=list(widgets)), **fields),
            status=status, scoped=True)

    def overridden(self, role, override, email="other@example.com"):
        """A member whose role in the project differs from the one in the organization."""
        token = self.member(role, email)
        with self.database() as db:
            user = db.execute("SELECT id FROM users WHERE email=?", (email,)).fetchone()[0]
        self.ask("PUT", f"{self.root}/members/{user}/project-roles/{self.c.project}",
                 dict(role=override), status=200)
        return token

    def foreign(self):
        return self.outsider()["organizations"][0]["id"]


class Dashboards(Boards):
    def test_create(self):
        self.ask("POST", "dashboards", b"{", status=400, scoped=True)
        self.ask("POST", "dashboards", dict(name="A"), status=422)
        self.ask("POST", "dashboards", dict(name="A", organizationId=self.foreign()), status=404)
        reader = self.member("readonly")
        self.ask("POST", "dashboards", dict(name="A"), status=403, scoped=True, token=reader)
        self.ask("POST", "dashboards", dict(name=" "), status=403, scoped=True, token=reader)
        self.ask("POST", "dashboards", b"{", status=400, scoped=True, token=reader)
        self.ask("POST", "dashboards", b"{", status=400)
        self.ask("POST", "dashboards", dict(name="A"), status=403, scoped=True,
                 token=self.overridden("user", "readonly", "limited@example.com"))

    def test_read_update_delete(self):
        board, other = self.board()["id"], self.board("Other")["id"]
        reader = self.member("readonly")
        self.ask("GET", "dashboards/abc", status=400)
        self.ask("GET", f"dashboards/{board}", status=200, token=reader)
        self.ask("PUT", "dashboards/abc", dict(name="B"), status=400)
        self.ask("PUT", f"dashboards/{FAR}", dict(name="B"), status=404)
        self.ask("PUT", f"dashboards/{board}", dict(name="B"), status=403, token=reader)
        self.ask("PUT", f"dashboards/{board}", dict(name="other"), status=422)
        self.ask("PUT", f"dashboards/{board}", dict(definition="x"), status=422)
        self.ask("PUT", f"dashboards/{board}", dict(definition=dict(schemaVersion=2)), status=422)
        for path, token in [(board, None), (FAR, None), ("abc", None), (board, reader)]:
            self.ask("PUT", f"dashboards/{path}", b"{", status=400, token=token)
        self.ask("DELETE", f"dashboards/{FAR}", status=200)
        self.ask("DELETE", "dashboards/abc", status=400)
        self.ask("DELETE", f"dashboards/{other}", status=403, token=reader)

    def test_apply(self):
        board = self.board()["id"]
        self.ask("PUT", "dashboards/abc/apply", dict(projectIds=[]), status=400)
        self.ask("PUT", f"dashboards/{FAR}/apply", dict(projectIds=[]), status=404)
        self.ask("PUT", f"dashboards/{board}/apply", dict(projectIds=[MISSING]), status=422)
        self.ask("PUT", f"dashboards/{FAR}/apply", b"{", status=400)
        self.ask("PUT", f"dashboards/{board}/apply", {}, status=400)
        limited = self.overridden("user", "readonly")
        self.ask("PUT", f"dashboards/{board}/apply", dict(projectIds=[]), status=403, token=limited)
        self.ask("DELETE", f"dashboards/{FAR}/apply/{self.c.project}", status=404)
        self.ask("DELETE", f"dashboards/abc/apply/{self.c.project}", status=400)
        self.ask("DELETE", f"dashboards/{board}/apply/abc", status=400)
        self.ask("DELETE", f"dashboards/{FAR}/apply/abc", status=400)
        self.ask("DELETE", f"dashboards/{board}/apply/{self.c.project}", status=403, token=limited)

    def test_copy(self):
        board = self.board()["id"]
        self.ask("POST", "dashboards/abc/copy", {}, status=400)
        self.ask("POST", f"dashboards/{FAR}/copy", {}, status=404)
        self.ask("POST", f"dashboards/{FAR}/copy", b"{", status=400)
        self.ask("POST", f"dashboards/{board}/copy", b"{", status=400)
        self.ask("POST", f"dashboards/{board}/copy", dict(applyToProjectIds=[MISSING]), status=422)
        self.ask("POST", f"dashboards/{board}/copy", dict(organizationId=self.foreign()), status=404)
        self.ask("POST", f"dashboards/{board}/copy", {}, status=403, token=self.member("readonly"))
        self.ask("POST", f"dashboards/{board}/copy", dict(applyToProjectIds=[self.c.project]), status=403,
                 token=self.overridden("user", "readonly", "limited@example.com"))

    def test_orders(self):
        self.ask("PUT", "dashboards/reorder", {}, status=400, scoped=True)
        self.ask("PUT", "dashboards/reorder", b"{", status=400, scoped=True)
        self.ask("PUT", "starred-widgets/reorder", {}, status=400, scoped=True)
        self.ask("PUT", "starred-widgets/reorder", b"{", status=400, scoped=True)

    def test_export(self):
        board = self.board()["id"]
        self.ask("GET", "dashboards/abc/export", status=400)
        self.ask("GET", f"dashboards/{FAR}/export", status=404)
        self.ask("GET", f"dashboards/{board}/export", status=200, token=self.member("readonly"))
        self.ask("GET", "dashboards/export", status=400)
        self.ask("GET", "dashboards/export?organizationId=abc", status=400)
        self.ask("GET", f"dashboards/export?organizationId={self.foreign()}", status=404)


class Imports(Boards):
    def imports(self, path, body):
        foreign = self.foreign()
        self.ask("POST", path, b"{", status=400, scoped=True)
        self.ask("POST", path, {}, status=400, scoped=True)
        self.ask("POST", path, dict(body, organizationId=foreign), status=404)
        self.ask("POST", path, body, status=422)
        self.ask("POST", path, body, status=403, scoped=True, token=self.member("readonly"))
        self.ask("POST", path, body, status=403, scoped=True,
                 token=self.overridden("user", "readonly", "limited@example.com"))
        self.ask("POST", path, dict(body, applyToProjectIds=[MISSING]), status=422, scoped=True)
        self.ask("POST", path, {}, status=400)
        self.ask("POST", path, dict(organizationId=foreign), status=400)
        return foreign

    def test_import(self):
        body = dict(data=dict(name="Imported", widgets=[WIDGET]))
        foreign = self.imports("dashboards/import", body)
        self.ask("POST", "dashboards/import", dict(body, mode="other", organizationId=foreign), status=422)
        self.ask("POST", "dashboards/import", dict(body, mode="other"), status=422, scoped=True)

    def test_import_as_an_agent(self):
        body = dict(data=dict(name="Imported", widgets=[WIDGET]))
        self.ask("PUT", f"{self.root}/agent-access", dict(agentWriteEnabled=True), status=200)
        limited = self.overridden("user", "readonly")
        token = dict(name="Agent", scope="write", expiresInDays=1)
        agent = self.ask("POST", "personal-access-tokens", token, status=201, token=limited)["token"]
        self.ask("POST", "dashboards/import", body, status=403, scoped=True, token=agent)
        owner = self.ask("POST", "personal-access-tokens", token, status=201)["token"]
        self.ask("POST", "dashboards/import", body, status=400, token=owner)
        self.ask("POST", "dashboards/import?projectId=abc", body, status=400, token=owner)
        self.ask("POST", "dashboards/import", dict(body, organizationId=self.org), status=422,
                 scoped=True, token=owner)
        self.ask("POST", "dashboards/import", dict(body, applyToProjectIds=[self.c.project]), status=422,
                 scoped=True, token=owner)
        self.ask("POST", "dashboards/import", body, status=201, scoped=True, token=owner)

    def test_grafana(self):
        self.imports("dashboards/import/grafana", dict(grafana=GRAFANA))


class Templates(Boards):
    def test_install(self):
        path, foreign = "dashboard-templates/golang/install", self.foreign()
        self.ask("POST", path, b"{", status=400, scoped=True)
        self.ask("POST", "dashboard-templates/nothing/install", {}, status=404, scoped=True)
        self.ask("POST", path, {}, status=422)
        self.ask("POST", path, dict(organizationId=foreign), status=404)
        self.ask("POST", path, {}, status=403, scoped=True, token=self.member("readonly"))
        self.ask("POST", path, dict(projectIds=[MISSING]), status=422, scoped=True)
        self.ask("POST", path, dict(projectIds=[self.c.project]), status=403, scoped=True,
                 token=self.overridden("user", "readonly", "limited@example.com"))
        self.ask("POST", path, b"{", status=400)
        self.ask("POST", "dashboard-templates/nothing/install", {}, status=404)
        self.ask("POST", "dashboard-templates/nothing/install", dict(organizationId=foreign), status=404)

    def test_populate_defaults(self):
        writer = self.overridden("readonly", "user")
        reader = self.member("readonly", "reader@example.com")
        self.ask("POST", "dashboards/populate-defaults", status=403, scoped=True, token=reader)
        self.ask("POST", "dashboards/populate-defaults", status=422, scoped=True, token=writer)
        for board in self.ask("GET", "dashboards", status=200, scoped=True)["dashboards"]:
            self.ask("DELETE", f"dashboards/{board['id']}", status=200)
        self.ask("POST", "dashboards/populate-defaults", status=403, scoped=True, token=writer)
        self.ask("POST", "dashboards/populate-defaults", status=201, scoped=True)


class Widgets(Boards):
    def test_widgets(self):
        board = self.board()["id"]
        widget = self.ask("POST", f"dashboards/{board}/widgets", WIDGET, status=201)["id"]
        reader = self.member("readonly")
        order = dict(widgetIds=[widget])
        for method, tail, body in [("POST", "widgets", WIDGET), ("PUT", "widgets/reorder", order),
                                   ("PUT", f"widgets/{widget}", WIDGET), ("DELETE", f"widgets/{widget}", None)]:
            self.ask(method, f"dashboards/abc/{tail}", body, status=400)
            self.ask(method, f"dashboards/{FAR}/{tail}", body, status=404)
            self.ask(method, f"dashboards/{board}/{tail}", body, status=403, token=reader)
        for path, token in [(board, None), (FAR, None), ("abc", None), (board, reader)]:
            self.ask("POST", f"dashboards/{path}/widgets", b"{", status=400, token=token)
            self.ask("POST", f"dashboards/{path}/widgets", dict(WIDGET, title=" "),
                     status=400 if path == "abc" else 422, token=token)
            self.ask("PUT", f"dashboards/{path}/widgets/reorder", b"{", status=400, token=token)
            self.ask("PUT", f"dashboards/{path}/widgets/reorder", {}, status=400, token=token)
            self.ask("PUT", f"dashboards/{path}/widgets/{widget}", b"{", status=400, token=token)
        self.ask("POST", f"dashboards/{board}/widgets", dict(title=" ", widgetType="nothing"), status=422)
        self.ask("PUT", f"dashboards/{board}/widgets/w_nothing", WIDGET, status=404)
        self.ask("DELETE", f"dashboards/{board}/widgets/w_nothing", status=200)
        self.ask("PUT", f"dashboards/{board}/widgets/{widget}", dict(WIDGET, title=" "), status=422)
        large = dict(WIDGET, config=dict(sources=[SOURCE], note="x" * 32768))
        self.ask("PUT", f"dashboards/{board}/widgets/{widget}", large, status=422)
        self.ask("PUT", f"dashboards/abc/widgets/{widget}", large, status=400)
        self.ask("PUT", f"dashboards/abc/widgets/{widget}", dict(WIDGET, title=" "), status=400)
        self.ask("PUT", f"dashboards/{board}/widgets/{widget}", large, status=422, token=reader)

    def test_stars(self):
        board = self.board(widgets=[WIDGET])["id"]
        widget = self.ask("GET", f"dashboards/{board}", status=200)["widgets"][0]["id"]
        star = f"dashboards/{board}/widgets/{widget}/star"
        self.ask("PUT", f"dashboards/abc/widgets/{widget}/star", {}, status=400, scoped=True)
        self.ask("PUT", f"dashboards/{FAR}/widgets/{widget}/star", {}, status=404, scoped=True)
        self.ask("PUT", f"dashboards/{board}/widgets/w_nothing/star", {}, status=404, scoped=True)
        self.ask("PUT", star, {}, status=403, scoped=True, token=self.member("readonly"))
        self.ask("PUT", star, {}, status=200, scoped=True,
                 token=self.overridden("readonly", "user", "writer@example.com"))
        row = self.ask("GET", "dashboards/starred", status=200, scoped=True)[0]["id"]
        layout = dict(colSpan=2, size="lg")
        self.ask("PUT", "starred-widgets/abc", layout, status=400, scoped=True)
        self.ask("PUT", f"starred-widgets/{row}", b"{", status=400, scoped=True)
        self.ask("PUT", f"starred-widgets/{row}", dict(layout, colSpan=0), status=422, scoped=True)
        self.ask("PUT", f"starred-widgets/{row}", dict(layout, colSpan=4), status=422, scoped=True)
        self.ask("PUT", f"starred-widgets/{row}", dict(layout, size="xl"), status=422, scoped=True)
        self.ask("PUT", f"starred-widgets/{FAR}", layout, status=404, scoped=True)
        self.ask("PUT", f"starred-widgets/{row}", layout, status=200, scoped=True)
        self.ask("DELETE", f"dashboards/{board}/apply/{self.c.project}", status=200)
        self.ask("PUT", star, {}, status=404, scoped=True)
        self.ask("PUT", f"starred-widgets/{row}", layout, status=404, scoped=True)


class Embeds(Boards):
    def test_embed(self):
        broken = dict(WIDGET, config=dict(sources=[dict(SOURCE, tagFilters="x")]))
        hidden = [dict(WIDGET, config=dict(sources=[source])) for source in [
            dict(name="time", aggregation="nothing"), *(dict(type=kind, query=REGEX[kind]) for kind in REGEX)]]
        board = self.board(widgets=[WIDGET, broken, *hidden])["id"]
        good, bad, *hidden = [w["id"] for w in self.ask("GET", f"dashboards/{board}", status=200)["widgets"]]
        self.ask("POST", f"dashboards/{FAR}/embed-token", status=404, scoped=True)
        self.ask("POST", "dashboards/abc/embed-token", status=400, scoped=True)
        self.ask("POST", f"dashboards/{board}/embed-token", status=403, scoped=True, token=self.member("readonly"))
        link = self.ask("POST", f"dashboards/{board}/embed-token", status=201, scoped=True)
        path = f"embedded-dashboards/{link['dashboardUuid']}"
        self.ask("GET", f"{path}/widgets/{good}", status=200, token=link["token"])
        self.ask("GET", f"{path}/widgets/w_nothing", status=404, token=link["token"])
        self.ask("GET", f"{path}/widgets/{bad}", status=422, token=link["token"])
        for widget in hidden:
            self.ask("GET", f"{path}/widgets/{widget}", status=422, token=link["token"])
        self.ask("DELETE", f"dashboards/{board}/apply/{self.c.project}", status=200)
        self.ask("GET", f"{path}/widgets/{good}", status=404, token=link["token"])
        self.ask("GET", path, status=404, token=link["token"])
        self.ask("POST", f"dashboards/{board}/embed-token", status=404, scoped=True)


class Metrics(Boards):
    def test_project_guard(self):
        for path in ["dashboard", "dashboard/overview", "metrics/application", "metrics/stats", "metrics/server"]:
            self.ask("GET", path, status=400)
            self.ask("GET", f"{path}?projectId=abc", status=400)
            self.ask("GET", f"{path}?projectId={MISSING}", status=403)

    def test_query_and_exemplars(self):
        window = {"from": iso(AT - 3600), "to": iso(AT)}
        self.ask("POST", "metrics/query", {}, status=400, scoped=True)
        self.ask("POST", "metrics/query", b"{", status=400, scoped=True)
        for kind in REGEX:
            source = dict(type=kind, query=REGEX[kind])
            self.ask("POST", "metrics/query", dict(window, queries=[source]), status=422, scoped=True)
        self.ask("POST", "metrics/exemplars", {}, status=400, scoped=True)
        self.ask("POST", "metrics/exemplars", b"{", status=400, scoped=True)
        for body in [{"name": "m", "from": iso(AT), "to": iso(AT - 3600)},
                     {"name": "m", "from": iso(AT - 732 * 86400), "to": iso(AT)},
                     dict(window, name="m", tagFilters={f"k{i}": "v" for i in range(21)})]:
            self.ask("POST", "metrics/exemplars", body, status=422, scoped=True)
        self.ask("POST", "metrics/exemplars", dict(window, name="m"), status=200, scoped=True)

    def test_discovery(self):
        backwards = f"from={iso(AT)}&to={iso(AT - 3600)}"
        long = f"from={iso(AT - 732 * 86400)}&to={iso(AT)}"
        for path in ["metrics/discover", "metrics/discover/instances"]:
            for query in [backwards, long]:
                self.ask("GET", f"{path}?{query}", status=422, scoped=True)
            self.ask("GET", f"{path}?from=yesterday&to=today", status=200, scoped=True)
        self.ask("GET", "metrics/discover/tags", status=400, scoped=True)
        self.ask("GET", "metrics/discover/tags?name=m", status=400, scoped=True)
        self.ask("GET", "metrics/discover/tags?key=k", status=400, scoped=True)
        self.ask("GET", f"metrics/discover/tags?name=m&key=k&{backwards}", status=200, scoped=True)
        self.ask("GET", "metrics/discover/org", status=400)
        self.ask("GET", "metrics/discover/org?organizationId=abc", status=400)
        self.ask("GET", f"metrics/discover/org?organizationId={self.foreign()}", status=404)

    def test_registry(self):
        self.ask("PUT", "metrics/registry", b"{", status=400, scoped=True)
        self.ask("PUT", "metrics/registry", {}, status=400, scoped=True)
        self.ask("PUT", "metrics/registry", dict(name="m", metricType="histogram"), status=400, scoped=True)
        self.ask("PUT", "metrics/registry", dict(name="m", metricType="gauge"), status=404, scoped=True)


if __name__ == "__main__":
    unittest.main()
