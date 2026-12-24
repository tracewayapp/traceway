"""Route checks: synthetic checks, status pages, incidents and post-mortems."""
import unittest

from checks import Checks
from server import AT, iso

PNG = b"\x89PNG\r\n\x1a\n" + bytes(256)
BROKEN = b'{"title":'


class Monitors(Checks):
    def check(self, project=None, **fields):
        body = dict(name="Shop", checkType="http", intervalSeconds=3600, timeoutSeconds=3, enabled=False,
                    failureThreshold=2, config=dict(url="https://example.invalid"), **fields)
        return self.c.call("POST", f"synthetics/checks?projectId={project or self.c.project}", body, status=201)

    def page(self, check, slug="shop", **fields):
        return self.c.call("POST", f"{self.root}/status-pages",
                           self.form(check, slug, **fields), status=201)

    def form(self, check, slug="shop", **fields):
        return dict(name="Shop", slug=slug, isPublic=False, checkIds=[check["id"]], **fields)

    def outage(self, check):
        """An incident a failing monitor opened: it has a check and a project, and no status page."""
        with self.database() as db, db:
            return db.execute("""INSERT INTO check_incidents(check_id,project_id,started_at,error_message)
                VALUES(?,?,?,'refused')""", (check["id"], check["projectId"], iso(AT))).lastrowid

    def agent(self):
        self.c.call("PUT", f"{self.root}/agent-access", dict(agentWriteEnabled=True))
        return self.c.call("POST", "personal-access-tokens",
                           dict(name="Agent", scope="write", expiresInDays=30), status=201)["token"]


class Incidents(Monitors):
    def test_organization(self):
        for method, path in (("GET", "incidents"), ("GET", "status-pages"), ("POST", "status-pages"),
                             ("GET", "incidents/1/updates"), ("PUT", "incidents/1"), ("DELETE", "status-pages/1")):
            self.ask(method, f"organizations/0/{path}", {}, status=403)
            self.ask(method, f"organizations/-1/{path}", {}, status=403)

    def test_status_page_incidents(self):
        page = self.page(self.check())
        base = f"{self.root}/status-pages"
        for key in ("abc", "1.5"):
            self.ask("GET", f"{base}/{key}/incidents", status=400)
            self.ask("POST", f"{base}/{key}/incidents", dict(title="Outage"), status=400)
        self.ask("POST", f"{base}/abc/incidents", BROKEN, status=400)
        self.ask("GET", f"{base}/999/incidents", status=404)
        self.ask("POST", f"{base}/999/incidents", dict(title="Outage"), status=404)
        self.ask("POST", f"{base}/999/incidents", BROKEN, status=400)
        self.ask("POST", f"{base}/999/incidents", dict(title=""), status=422)
        self.ask("POST", f"{base}/{page['id']}/incidents", dict(title=""), status=422)

    def test_incident(self):
        check = self.check()
        page = self.page(check)
        base = f"{self.root}/incidents"
        manual = self.c.call("POST", f"{self.root}/status-pages/{page['id']}/incidents",
                             dict(title="Outage", message="Checking"), status=201)["id"]
        auto = self.outage(check)
        for key in ("abc", "1.5"):
            self.ask("GET", f"{base}/{key}/updates", status=400)
            self.ask("PUT", f"{base}/{key}", dict(title="Outage"), status=400)
            self.ask("DELETE", f"{base}/{key}", status=400)
        self.ask("GET", f"{base}/999/updates", status=404)
        self.ask("PUT", f"{base}/999", dict(title="Outage"), status=404)
        self.ask("PUT", f"{base}/abc", BROKEN, status=400)
        self.ask("PUT", f"{base}/999", dict(title="t" * 201), status=404)
        self.ask("DELETE", f"{base}/999", status=404)

        times = dict(title="Outage", startedAt=iso(AT), resolvedAt=iso(AT - 60))
        self.ask("PUT", f"{base}/{manual}", dict(times, startedAt="yesterday"), status=422)
        self.ask("PUT", f"{base}/{manual}", dict(times, resolvedAt="today"), status=422)
        self.ask("PUT", f"{base}/{manual}", dict(times, startedAt="yesterday", resolvedAt="today"), status=422)
        self.ask("PUT", f"{base}/{manual}", times, status=422)
        self.ask("PUT", f"{base}/{manual}", dict(title="", startedAt="yesterday"), status=422)
        self.ask("PUT", f"{base}/{manual}", dict(title="Outage", resolvedAt=iso(AT - 86400)), status=422)
        self.ask("PUT", f"{base}/{auto}", dict(title="Outage", startedAt=iso(AT)), status=422)
        self.ask("PUT", f"{base}/{auto}", dict(resolvedAt=""), status=422)
        self.ask("PUT", f"{base}/{auto}", dict(title="t" * 201, resolvedAt=""), status=422)
        self.assertEqual(self.ask("PUT", f"{base}/{manual}", dict(title="Outage", startedAt=""), status=200)["title"],
                         "Outage")
        self.assertEqual(self.ask("PUT", f"{base}/{auto}", dict(title=""), status=200)["title"], "")
        self.ask("DELETE", f"{base}/{auto}", status=422)
        self.ask("DELETE", f"{base}/{manual}", status=200)
        self.ask("DELETE", f"{base}/{manual}", status=404)

    def test_incident_updates(self):
        check = self.check()
        page = self.page(check)
        base = f"{self.root}/incidents"
        first, second = (self.c.call("POST", f"{self.root}/status-pages/{page['id']}/incidents",
                                     dict(title=title, message="Checking"), status=201)["id"]
                         for title in ("Outage", "Slow"))
        note = dict(status="update", message="Still checking")
        for key in ("abc", "1.5"):
            self.ask("POST", f"{base}/{key}/updates", note, status=400)
            self.ask("DELETE", f"{base}/{key}/updates/1", status=400)
            self.ask("DELETE", f"{base}/{first}/updates/{key}", status=400)
        self.ask("DELETE", f"{base}/abc/updates/abc", status=400)
        self.ask("DELETE", f"{base}/999/updates/abc", status=400)
        self.ask("POST", f"{base}/abc/updates", BROKEN, status=400)
        self.ask("POST", f"{base}/abc/updates", dict(status="closed"), status=400)
        self.ask("POST", f"{base}/999/updates", note, status=404)
        self.ask("POST", f"{base}/999/updates", dict(status="closed"), status=404)
        self.ask("DELETE", f"{base}/999/updates/1", status=404)
        self.ask("DELETE", f"{base}/{first}/updates/999", status=404)
        other = self.ask("POST", f"{base}/{second}/updates", note, status=201)["id"]
        self.ask("DELETE", f"{base}/{first}/updates/{other}", status=404)
        self.ask("DELETE", f"{base}/{second}/updates/{other}", status=200)
        self.ask("POST", f"{base}/{self.outage(check)}/updates", dict(status="resolved"), status=422)


class StatusPages(Monitors):
    def test_ids(self):
        check = self.check()
        base = f"{self.root}/status-pages"
        self.ask("POST", base, BROKEN, status=400)
        for key in ("abc", "1.5"):
            self.ask("PUT", f"{base}/{key}", self.form(check), status=400)
            self.ask("PUT", f"{base}/{key}", BROKEN, status=400)
            self.ask("DELETE", f"{base}/{key}", status=400)
            self.ask("POST", f"{base}/{key}/logo", PNG, status=400)
        self.ask("PUT", f"{base}/999", self.form(check), status=404)
        self.ask("PUT", f"{base}/999", BROKEN, status=400)
        self.ask("PUT", f"{base}/999", dict(name=""), status=404)
        self.ask("PUT", f"{base}/999", self.form(check, expectedUpdatedAt="yesterday"), status=404)
        self.ask("DELETE", f"{base}/999", status=404)
        self.ask("POST", f"{base}/999/logo", PNG, status=404)
        self.ask("POST", f"{base}/999/logo", b"<svg/>", status=404)

    def test_update(self):
        check = self.check()
        page = self.page(check)
        self.page(check, "other", customDomain="status.example.com")
        path = f"{self.root}/status-pages/{page['id']}"
        self.ask("PUT", path, self.form(check, "other"), status=422)
        self.ask("PUT", path, self.form(check, customDomain="status.example.com"), status=422)
        self.ask("PUT", path, self.form(check, "other", customDomain="status.example.com"), status=422)
        self.ask("PUT", path, self.form(check, expectedUpdatedAt="yesterday"), status=422)
        self.ask("PUT", path, dict(name="", expectedUpdatedAt="yesterday"), status=422)
        self.ask("PUT", path, self.form(check, expectedUpdatedAt=iso(AT)), status=409)
        self.ask("PUT", path, dict(name="", expectedUpdatedAt=iso(AT)), status=409)
        self.ask("PUT", path, dict(name="", expectedUpdatedAt=page["updatedAt"]), status=422)
        saved = self.ask("PUT", path, self.form(check, description="Shop status", expectedUpdatedAt=page["updatedAt"]),
                         status=200)
        self.assertNotEqual(saved["updatedAt"], page["updatedAt"])
        self.ask("PUT", path, self.form(check, expectedUpdatedAt=page["updatedAt"]), status=409)
        self.ask("PUT", path, self.form(check, expectedUpdatedAt=saved["updatedAt"]), status=200)
        self.ask("PUT", path, self.form(check), status=200)

    def test_agent_update(self):
        check = self.check()
        page = self.page(check)
        token = self.agent()
        path = f"{self.root}/status-pages/{page['id']}"
        listed = self.ask("GET", f"{self.root}/status-pages", token=token, status=200)["statusPages"]
        self.assertEqual([each["updatedAt"] for each in listed], [page["updatedAt"]])
        self.ask("PUT", path, self.form(check), token=token, scoped=True, status=422)
        self.ask("PUT", path, dict(name=""), token=token, scoped=True, status=422)
        self.ask("PUT", f"{self.root}/status-pages/999", self.form(check), token=token, scoped=True, status=404)
        self.ask("PUT", path, self.form(check, expectedUpdatedAt="yesterday"), token=token, scoped=True, status=422)
        self.ask("PUT", path, self.form(check, expectedUpdatedAt=iso(AT)), token=token, scoped=True, status=409)
        saved = self.ask("PUT", path, self.form(check, description="Shop status", expectedUpdatedAt=page["updatedAt"]),
                         token=token, scoped=True, status=200)
        self.ask("PUT", path, self.form(check, expectedUpdatedAt=page["updatedAt"]), token=token, scoped=True,
                 status=409)
        self.ask("PUT", path, self.form(check, expectedUpdatedAt=page["updatedAt"]), token=token, status=400)
        self.ask("DELETE", path, token=token, scoped=True, status=200)
        self.ask("DELETE", path, token=token, scoped=True, status=404)
        self.ask("POST", f"{self.root}/status-pages", self.form(check, "agent"), token=token, scoped=True, status=201)
        self.assertEqual(saved["description"], "Shop status")


class PostMortems(Monitors):
    def test_ids(self):
        for key in ("abc", "0"):
            self.ask("GET", f"post-mortems/{key}", scoped=True, status=400)
            self.ask("GET", f"post-mortems/{key}/activity", scoped=True, status=400)
            self.ask("PUT", f"post-mortems/{key}", dict(title="Outage"), scoped=True, status=400)
            self.ask("PUT", f"post-mortems/{key}", BROKEN, scoped=True, status=400)
            self.ask("DELETE", f"post-mortems/{key}", scoped=True, status=400)
        self.ask("POST", "post-mortems", BROKEN, scoped=True, status=400)
        self.ask("POST", "post-mortems", dict(title="Outage", tags="one"), scoped=True, status=400)
        self.ask("PUT", "post-mortems/999", dict(title="Outage"), scoped=True, status=404)
        self.ask("PUT", "post-mortems/999", BROKEN, scoped=True, status=400)
        self.ask("PUT", "post-mortems/999", dict(title=""), scoped=True, status=404)
        self.ask("DELETE", "post-mortems/999", scoped=True, status=404)
        self.assertEqual(self.ask("GET", "post-mortems/999/activity", scoped=True, status=200), dict(events=[]))

    def test_incident_link(self):
        other = self.c.call("POST", "projects", dict(name="Other", framework="gin"), scoped=True, status=201)["id"]
        elsewhere = self.outage(self.check(other))
        here = self.outage(self.check())
        document = self.c.call("POST", "post-mortems", dict(title="Outage"), scoped=True, status=201)
        path = f"post-mortems/{document['id']}"
        self.ask("PUT", path, dict(title="Outage", incidentId=999), scoped=True, status=422)
        self.ask("PUT", path, dict(title="Outage", incidentId=elsewhere), scoped=True, status=422)
        self.ask("PUT", path, dict(title="", incidentId=999), scoped=True, status=422)
        self.ask("PUT", path, dict(title="Outage", incidentId=999, expectedUpdatedAt=iso(AT)), scoped=True, status=409)
        self.ask("PUT", path, dict(title="", expectedUpdatedAt=iso(AT)), scoped=True, status=409)
        self.ask("POST", "post-mortems", dict(title="Outage", incidentId=999), scoped=True, status=422)
        self.ask("POST", "post-mortems", dict(title="Outage", incidentId=elsewhere), scoped=True, status=422)
        self.assertEqual(self.ask("PUT", path, dict(title="Outage", incidentId=here), scoped=True,
                                  status=200)["incidentId"], here)
        self.ask("POST", "post-mortems", dict(title="Again", incidentId=here), scoped=True, status=422)
        self.ask("PUT", f"{path}?projectId={other}", dict(title="Outage"), status=404)
        self.ask("DELETE", f"{path}?projectId={other}", status=404)
        self.ask("DELETE", path, scoped=True, status=200)
        self.ask("DELETE", path, scoped=True, status=404)


class SyntheticChecks(Monitors):
    def test_ids(self):
        other = self.c.call("POST", "projects", dict(name="Other", framework="gin"), scoped=True, status=201)["id"]
        foreign = self.check(other)["id"]
        body = dict(name="Shop", intervalSeconds=3600, timeoutSeconds=3, failureThreshold=2)
        self.ask("POST", "synthetics/checks", BROKEN, scoped=True, status=400)
        self.ask("POST", "synthetics/checks", dict(name=5), scoped=True, status=400)
        for key in ("abc", "1.5"):
            self.ask("GET", f"synthetics/checks/{key}", scoped=True, status=400)
            self.ask("PUT", f"synthetics/checks/{key}", body, scoped=True, status=400)
            self.ask("PUT", f"synthetics/checks/{key}", BROKEN, scoped=True, status=400)
            self.ask("DELETE", f"synthetics/checks/{key}", scoped=True, status=400)
            self.ask("POST", f"synthetics/checks/{key}/run", {}, scoped=True, status=400)
            self.ask("POST", f"synthetics/checks/{key}/series", {}, scoped=True, status=400)
            self.ask("POST", f"synthetics/checks/{key}/series", BROKEN, scoped=True, status=400)
        for key in (999, foreign, 0):
            self.ask("GET", f"synthetics/checks/{key}", scoped=True, status=404)
            self.ask("PUT", f"synthetics/checks/{key}", body, scoped=True, status=404)
            self.ask("PUT", f"synthetics/checks/{key}", dict(name=""), scoped=True, status=404)
            self.ask("DELETE", f"synthetics/checks/{key}", scoped=True, status=404)
            self.ask("POST", f"synthetics/checks/{key}/run", {}, scoped=True, status=404)
        self.ask("PUT", "synthetics/checks/999", BROKEN, scoped=True, status=400)

    def test_update(self):
        check = self.check()["id"]
        body = dict(name="Shop", intervalSeconds=3600, timeoutSeconds=3, failureThreshold=2)
        for change in (dict(name=" "), dict(name="n" * 201), dict(intervalSeconds=29), dict(timeoutSeconds=121),
                       dict(failureThreshold=11), dict(config={}), dict(config=dict(url="ftp://example.invalid")),
                       dict(config=dict(url="https://example.invalid", method="TRACE")), dict(config=[])):
            self.ask("PUT", f"synthetics/checks/{check}", dict(body, **change), scoped=True, status=422)
        saved = self.ask("PUT", f"synthetics/checks/{check}", dict(body, checkType="tcp"), scoped=True, status=200)
        self.assertEqual((saved["checkType"], saved["config"]), ("http", dict(url="https://example.invalid")))

    def test_files_and_series(self):
        check = self.check()["id"]
        self.ask("GET", f"synthetics/screenshot?key=synthetics/{self.c.project}/1/missing.png", scoped=True, status=404)
        self.ask("GET", f"synthetics/output?key=synthetics/{self.c.project}/1/missing.log", scoped=True, status=404)
        self.ask("GET", f"synthetics/output?key=synthetics/{self.c.project}/1/missing.png", scoped=True, status=400)
        for body in (dict(fromDate="yesterday"), dict(toDate="today"), dict(fromDate="yesterday", toDate="today"),
                     dict(fromDate="2026-01-01"), dict(toDate="2026-01-01T00:00:00")):
            self.ask("POST", f"synthetics/checks/{check}/series", body, scoped=True, status=400)
        self.ask("POST", "synthetics/checks/abc/series", dict(fromDate="yesterday"), scoped=True, status=400)


class BrowserChecks(Monitors):
    settings = dict(SYNTHETICS_BROWSER_MODE="remote", SYNTHETICS_RUNNER_SECRET="runner-secret-for-the-checks")

    def test_agent_update(self):
        body = dict(name="Login", intervalSeconds=3600, timeoutSeconds=30, failureThreshold=2, enabled=False)
        script = dict(script="test('login', async ({ page }) => {})")
        check = self.c.call("POST", "synthetics/checks", dict(body, checkType="browser", config=script),
                            scoped=True, status=201)["id"]
        token = self.agent()
        path = f"synthetics/checks/{check}"
        self.ask("PUT", path, dict(body, config=script), token=token, scoped=True, status=403)
        self.ask("PUT", path, dict(name="", config=script), token=token, scoped=True, status=403)
        self.ask("PUT", path, dict(name=""), token=token, scoped=True, status=422)
        self.ask("PUT", "synthetics/checks/999", dict(body, config=script), token=token, scoped=True, status=404)
        self.assertEqual(self.ask("PUT", path, dict(body, name="Sign in"), token=token, scoped=True,
                                  status=200)["name"], "Sign in")
        self.ask("PUT", path, dict(body, config=script), scoped=True, status=200)
        self.ask("POST", "synthetics/checks", dict(body, checkType="browser", config=script), token=token,
                 scoped=True, status=403)


if __name__ == "__main__":
    unittest.main()
