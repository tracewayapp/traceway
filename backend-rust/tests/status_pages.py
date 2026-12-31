from contextlib import closing
from datetime import datetime, timedelta
import re
import sqlite3
import time
import unittest
import uuid
from server import AT, REGISTRATION, fresh, iso, PAGE

SCOPE = {"error":"This credential is read-only. Writes need a write token: create one in the dashboard, or log in with traceway-write."}
DISABLED = {"error":"Agent write access is turned off for this organization. An organization admin can turn it on in Settings > Agent Access."}
DASHBOARD = {"error":"This endpoint is not available to personal access tokens, the CLI, or MCP clients. Use the Traceway dashboard."}
REQUIRED = {"error":"expectedUpdatedAt is required for agent updates. Use updatedAt from the status page list."}
MALFORMED = {"error":"expectedUpdatedAt must be an RFC3339 timestamp."}
CHANGED = {"error":"Status page changed since it was read. List status pages again and review the changes before saving."}
MISSING = {"error":"Status page not found"}
REVISION = re.compile(r"\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(\.\d{0,5}[1-9])?Z")
PNG = b"\x89PNG\r\n\x1a\n"+bytes(256)


def moment(text):
    return datetime.fromisoformat(text.replace("Z", "+00:00"))


class Managed(unittest.TestCase):
    def setUp(self):
        c = self.c = self.enterContext(fresh())
        owner = c.register()
        self.owner = owner["user"]["id"]
        self.org = owner["organizations"][0]["id"]
        self.pages = f"organizations/{self.org}/status-pages"
        self.check = self.monitor("Shop")
        self.data = dict(name="Shop",slug="shop",checkIds=[self.check])

    def monitor(self, name, project=None):
        path = "synthetics/checks?projectId=" + (project or self.c.project)
        return self.c.call("POST", path, dict(name=name,checkType="http",intervalSeconds=3600,timeoutSeconds=3,
            enabled=False,failureThreshold=2,config=dict(url="https://example.invalid")), status=201)["id"]

    def pat(self, scope="write"):
        return self.c.call("POST", "personal-access-tokens", dict(name=scope,scope=scope,expiresInDays=1),
                           status=201)

    def enable(self, on=True):
        self.c.call("PUT", f"organizations/{self.org}/agent-access", dict(agentWriteEnabled=on))

    def listed(self, token=None):
        return self.c.call("GET", self.pages, token=token)["statusPages"]

    def events(self):
        return self.c.call("GET", f"organizations/{self.org}/agent-activity?pageSize=100")["data"]

    def refuse(self, method, path, data, message, status=422, **kw):
        reply = self.c.call(method, path, data, status=status, **kw)
        if message == "Invalid request body":
            self.assertEqual(reply["error"].split(":")[0], message)
        else:
            self.assertEqual(reply, {"error":message})

    def test_validation(self):
        c, data = self.c, self.data
        domain = "Custom domain must be a bare hostname like status.example.com (no scheme or path)."
        cases = [
            (dict(name="  "), "Name is required."),
            (dict(name="", slug="!"), "Name is required."),
            (dict(name="n"*201), "Name must be 200 characters or fewer."),
            (dict(name="界"*67), "Name must be 200 characters or fewer."),
            (dict(slug=""), "Slug must be 3-60 characters of lowercase letters, digits, and hyphens."),
            (dict(slug="ab"), "Slug must be 3-60 characters of lowercase letters, digits, and hyphens."),
            (dict(slug="-ab"), "Slug must be 3-60 characters of lowercase letters, digits, and hyphens."),
            (dict(slug="ab-"), "Slug must be 3-60 characters of lowercase letters, digits, and hyphens."),
            (dict(slug="a_b"), "Slug must be 3-60 characters of lowercase letters, digits, and hyphens."),
            (dict(slug="a"*61), "Slug must be 3-60 characters of lowercase letters, digits, and hyphens."),
            (dict(slug="a b", checkIds=[]), "Slug must be 3-60 characters of lowercase letters, digits, and hyphens."),
            (dict(checkIds=[]), "Select at least one check."),
            (dict(checkIds=None), "Select at least one check."),
            (dict(checkIds=[self.check]*51), "A status page can show at most 50 checks."),
            (dict(checkIds=[], description="d"*501), "Select at least one check."),
            (dict(description="d"*501), "Description must be 500 characters or fewer."),
            (dict(description="界"*167), "Description must be 500 characters or fewer."),
            (dict(description="d"*501, customDomain="x"), "Description must be 500 characters or fewer."),
            (dict(customDomain="https://status.example.com"), domain),
            (dict(customDomain="status"), domain),
            (dict(customDomain="status.example.com/path"), domain),
            (dict(customDomain="-a.example.com"), domain),
            (dict(customDomain="status.example.com", checkIds=[999]), "One of the selected checks does not belong to this organization."),
            (dict(customDomain="127.0.0.1"), "Custom domain must not be the host Traceway itself is served on."),
            (dict(customDomain="127.0.0.1", checkIds=[999]), "Custom domain must not be the host Traceway itself is served on."),
            (dict(checkIds=[self.check, 999]), "One of the selected checks does not belong to this organization."),
            (dict(checkIds=[0]), "One of the selected checks does not belong to this organization."),
            (dict(checkIds=[-1]), "One of the selected checks does not belong to this organization."),
        ]
        for change, message in cases:
            with self.subTest(change=str(change)[:60]):
                self.refuse("POST", self.pages, dict(data, **change), message)
        for body in [dict(data, name=1), dict(data, slug=[]), dict(data, isPublic="yes"), dict(data, checkIds="1"),
                     dict(data, checkIds=["1"]), dict(data, checkIds=[None]), dict(data, checkIds=[1.5]), dict(data, description=1),
                     dict(data, customDomain=False), dict(data, expectedUpdatedAt=1), b"[]", b"{", b"", b'"x"', b"null"]:
            with self.subTest(body=str(body)[:60]):
                self.refuse("POST", self.pages, body, "Invalid request body", 400)
        self.refuse("POST", self.pages, dict(name=None,slug=None,isPublic=None,checkIds=None,description=None,
                                             customDomain=None,expectedUpdatedAt=None), "Name is required.")
        self.assertEqual(self.listed(), [])
        first = c.call("POST", self.pages, dict(name="  Shop  ",slug=" SHOP ",checkIds=[self.check, self.check],
            description="  About  ",customDomain=" Status.Example.COM ",expectedUpdatedAt="ignored",
            unknown=True, id=99, organizationId=99, logoKey="x", createdAt="2020-01-01T00:00:00Z"), status=201)
        self.assertEqual(set(first), {"id","organizationId","slug","name","isPublic","checkIds","description",
                                      "customDomain","logoKey","createdAt","updatedAt"})
        self.assertEqual({k:first[k] for k in first if k not in ("id","createdAt","updatedAt")},
            dict(organizationId=self.org,slug="shop",name="Shop",isPublic=False,checkIds=[self.check, self.check],
                 description="About",customDomain="status.example.com",logoKey=""))
        self.assertEqual(first["createdAt"], first["updatedAt"])
        self.assertTrue(REVISION.fullmatch(first["updatedAt"]), first["updatedAt"])
        self.assertEqual(self.listed(), [first])
        self.refuse("POST", self.pages, dict(data, slug="SHOP"), "This slug is already taken.")
        self.refuse("POST", self.pages, dict(data, slug="shop", checkIds=[999]),
                    "One of the selected checks does not belong to this organization.")
        self.refuse("POST", self.pages, dict(data, slug="other", customDomain="STATUS.example.com"),
                    "This custom domain is already used by another status page.")
        second = c.call("POST", self.pages, dict(data, slug="a-1", name="n"*200, description="d"*500,
                                                isPublic=True, checkIds=[self.check]*50), status=201)
        self.assertEqual((second["isPublic"], second["customDomain"], len(second["checkIds"])), (True, "", 50))
        url = f"{self.pages}/{second['id']}"
        self.refuse("PUT", url, dict(data, slug="shop"), "This slug is already taken.")
        self.refuse("PUT", url, dict(data, slug="a-1", customDomain="status.example.com"),
                    "This custom domain is already used by another status page.")
        for change, message in cases:
            with self.subTest(update=str(change)[:60]):
                self.refuse("PUT", url, dict(dict(data, slug="a-1"), **change), message)
        self.refuse("PUT", url, b"{", "Invalid request body", 400)
        self.refuse("PUT", f"{self.pages}/999", b"{", "Invalid request body", 400)
        self.refuse("PUT", f"{self.pages}/999", dict(data, name=""), "Status page not found", 404)
        for key in "0", "-1":
            self.refuse("PUT", f"{self.pages}/{key}", data, "Status page not found", 404)
            self.refuse("DELETE", f"{self.pages}/{key}", None, "Status page not found", 404)
        for key in "x", "1.5":
            self.refuse("PUT", f"{self.pages}/{key}", data, "Invalid request parameters", 400)
            self.refuse("DELETE", f"{self.pages}/{key}", None, "Invalid request parameters", 400)
        self.refuse("PUT", f"{self.pages}/x", b"{", "Invalid request parameters", 400)
        self.refuse("DELETE", f"{self.pages}/999", None, "Status page not found", 404)
        self.assertEqual(self.listed()[0], first)
        self.assertEqual(self.listed()[1], second)
        kept = c.call("PUT", url, dict(data, slug="a-1", customDomain="second.example.com"))
        self.assertEqual(c.call("PUT", url, dict(data, slug="a-1", customDomain="Second.example.com"))["customDomain"],
                         "second.example.com")
        self.assertEqual((kept["name"], kept["description"], kept["isPublic"], kept["checkIds"]),
                         ("Shop", "", False, [self.check]))

    def test_revisions(self):
        c = self.c
        page = c.call("POST", self.pages, self.data, status=201)
        url = f"{self.pages}/{page['id']}"
        seen = [page["updatedAt"]]
        def update(status=200, **change):
            reply = c.call("PUT", url, dict(self.data, **change), status=status)
            if status == 200:
                self.assertTrue(REVISION.fullmatch(reply["updatedAt"]), reply["updatedAt"])
                self.assertGreater(moment(reply["updatedAt"]), moment(seen[-1]))
                self.assertEqual(reply["createdAt"], page["createdAt"])
                self.assertEqual(self.listed(), [reply])
                seen.append(reply["updatedAt"])
            return reply
        update()
        update(expectedUpdatedAt="")
        self.assertEqual(update(409, expectedUpdatedAt=page["updatedAt"], name="Stale"), CHANGED)
        self.assertEqual(update(409, expectedUpdatedAt=page["updatedAt"], name=""), CHANGED)
        self.assertEqual(self.listed()[0]["name"], "Shop")
        for value in ["invalid", "2026-01-01", "2026-01-01T00:00:00", "1767225600",
                      " " + seen[-1], seen[-1] + " ", "null"]:
            with self.subTest(value=value):
                self.assertEqual(update(422, expectedUpdatedAt=value), MALFORMED)
                self.assertEqual(update(422, expectedUpdatedAt=value, name=""), MALFORMED)
        self.assertEqual(c.call("PUT", f"{self.pages}/999", dict(self.data, expectedUpdatedAt="invalid"), status=404),
                         MISSING)
        update(expectedUpdatedAt=seen[-1], name="Fresh")
        at = moment(seen[-1])
        update(expectedUpdatedAt=at.isoformat())
        at = moment(seen[-1])
        update(expectedUpdatedAt=at.astimezone(tz=__import__("datetime").timezone(timedelta(hours=5, minutes=30)))
               .isoformat())
        at = moment(seen[-1])
        update(expectedUpdatedAt=at.strftime("%Y-%m-%dT%H:%M:%S.") + f"{at.microsecond:06d}000Z")
        at = moment(seen[-1])
        for delta in -1, 1:
            late = (at + timedelta(microseconds=delta)).isoformat().replace("+00:00", "Z")
            self.assertEqual(update(409, expectedUpdatedAt=late), CHANGED)
        current = self.listed()[0]
        self.assertEqual(current["updatedAt"], seen[-1])
        self.assertEqual(c.call("PUT", url, dict(self.data, expectedUpdatedAt=seen[-1], slug="!"), status=422),
            {"error":"Slug must be 3-60 characters of lowercase letters, digits, and hyphens."})
        self.assertEqual(self.listed(), [current])
        with closing(sqlite3.connect(c.directory / "traceway.db")) as db, db:
            stored, = db.execute("SELECT updated_at FROM status_pages").fetchone()
            db.execute("UPDATE status_pages SET updated_at=?", (re.sub(r"^\d{4}", "2999", stored),))
        ahead = self.listed()[0]["updatedAt"]
        self.assertTrue(ahead.startswith("2999-"))
        seen.append(ahead)
        bumped = update(expectedUpdatedAt=ahead)
        self.assertEqual(moment(bumped["updatedAt"]) - moment(ahead), timedelta(microseconds=1))
        logo = c.call("POST", url + "/logo", PNG)
        self.assertEqual(moment(logo["updatedAt"]) - moment(bumped["updatedAt"]), timedelta(microseconds=1))
        self.assertEqual(logo["logoKey"], f"statuspages/{page['id']}/logo")
        self.assertEqual(self.listed(), [logo])
        self.assertEqual(update(409, expectedUpdatedAt=bumped["updatedAt"]), CHANGED)
        seen.append(logo["updatedAt"])
        self.assertEqual(c.call("POST", url + "/logo", b"<svg/>", status=422),
                         {"error":"The logo must be a PNG or JPEG image."})
        self.assertEqual(c.call("POST", url + "/logo", bytes(1 << 20) + b"x", status=422),
                         {"error":"The logo must be 1MB or smaller."})
        self.assertEqual(c.call("POST", f"{self.pages}/999/logo", b"<svg/>", status=404), MISSING)
        self.assertEqual(self.listed(), [logo])
        update(expectedUpdatedAt=logo["updatedAt"])
        self.assertEqual(self.listed()[0]["logoKey"], logo["logoKey"])
        self.assertEqual(c.call("DELETE", url), {"deleted":True})
        self.assertEqual(c.call("DELETE", url, status=404), MISSING)
        self.assertEqual(c.call("PUT", url, self.data, status=404), MISSING)
        self.assertEqual(self.listed(), [])

    def test_agent_lifecycle(self):
        c = self.c
        self.enable()
        token = self.pat()
        agent = dict(token=token["token"], scoped=True)
        created = c.call("POST", self.pages, dict(self.data, isPublic=True), status=201, **agent)
        url = f"{self.pages}/{created['id']}"
        self.assertTrue(created["isPublic"])
        self.assertEqual(self.listed(token["token"]), [created])
        self.assertEqual(c.call("GET", "status/shop", token="")["name"], "Shop")
        self.assertEqual(c.call("PUT", url, self.data, status=422, **agent), REQUIRED)
        self.assertEqual(c.call("PUT", url, dict(self.data, expectedUpdatedAt=""), status=422, **agent), REQUIRED)
        self.assertEqual(c.call("PUT", url, dict(self.data, expectedUpdatedAt="", name=""), status=422, **agent),
                         REQUIRED)
        self.assertEqual(c.call("PUT", url, dict(self.data, expectedUpdatedAt="invalid"), status=422, **agent),
                         MALFORMED)
        self.assertEqual(c.call("PUT", f"{self.pages}/999", self.data, status=404, **agent), MISSING)
        self.refuse("PUT", url, b"{", "Invalid request body", 400, **agent)
        self.assertEqual(self.listed(), [created])
        updated = c.call("PUT", url, dict(self.data, name="Renamed", slug="store",
                                         expectedUpdatedAt=created["updatedAt"]), **agent)
        self.assertGreater(moment(updated["updatedAt"]), moment(created["updatedAt"]))
        self.assertEqual((updated["name"], updated["slug"], updated["isPublic"]), ("Renamed", "store", False))
        c.call("GET", "status/shop", token="", status=404)
        c.call("GET", "status/store", token="", status=404)
        manual = c.call("PUT", url, dict(self.data, name="Dashboard", slug="store", isPublic=True))
        self.assertEqual(c.call("GET", "status/store", token="")["name"], "Dashboard")
        for stale in created["updatedAt"], updated["updatedAt"]:
            self.assertEqual(c.call("PUT", url, dict(self.data, name="Stale", expectedUpdatedAt=stale),
                                    status=409, **agent), CHANGED)
        self.assertEqual(self.listed(token["token"]), [manual])
        self.assertEqual(c.call("PUT", url, dict(self.data, slug="!", expectedUpdatedAt=manual["updatedAt"]),
            status=422, **agent), {"error":"Slug must be 3-60 characters of lowercase letters, digits, and hyphens."})
        self.assertEqual(c.call("DELETE", f"{self.pages}/999", status=404, **agent), MISSING)
        self.assertEqual(c.call("DELETE", f"{self.pages}/x", status=400, **agent), {"error":"Invalid request parameters"})
        self.assertEqual(c.call("DELETE", url, **agent), {"deleted":True})
        self.assertEqual(self.listed(token["token"]), [])
        rows = self.events()
        self.assertEqual([(r["method"], r["statusCode"]) for r in reversed(rows)], [("POST",201),
            ("PUT",422), ("PUT",422), ("PUT",422), ("PUT",422), ("PUT",404), ("PUT",400), ("PUT",200),
            ("PUT",409), ("PUT",409), ("PUT",422), ("DELETE",404), ("DELETE",400), ("DELETE",200)])
        for row in rows:
            route = "/api/organizations/:organizationId/status-pages"
            self.assertEqual(row["route"], route if row["method"] == "POST" else route + "/:id")
            self.assertEqual((row["projectId"], row["projectName"]), (c.project, "Orders"))
            self.assertEqual((row["credentialKind"], row["credentialRef"], row["credentialName"]),
                             ("pat", token["id"], "write"))
            self.assertEqual((row["userId"], row["userEmail"]), (self.owner, REGISTRATION["email"]))

    def test_agent_gate(self):
        c = self.c
        page = c.call("POST", self.pages, self.data, status=201)
        url = f"{self.pages}/{page['id']}"
        body = dict(self.data, expectedUpdatedAt=page["updatedAt"])
        writes = [("POST", self.pages, dict(self.data, slug="second")), ("PUT", url, body), ("DELETE", url, None)]
        read, write = self.pat("read")["token"], self.pat()["token"]
        challenge = 'Bearer error="insufficient_scope", scope="traceway:write"'
        for method, path, data in writes:
            with self.subTest(method=method):
                self.assertEqual(c.call(method, path, data, token=read, scoped=True, status=403), SCOPE)
                self.assertEqual(c.last_headers["WWW-Authenticate"], challenge)
                self.assertEqual(c.call(method, path, data, token=read, status=403), SCOPE)
                self.assertEqual(c.call(method, path, data, token=write, status=400), {"error":"projectId is required"})
                self.assertEqual(c.call(method, path + "?projectId=", data, token=write, status=400),
                                 {"error":"projectId is required"})
                self.assertEqual(c.call(method, path + "?projectId=missing", data, token=write, status=400),
                                 {"error":"projectId is required"})
                self.assertEqual(c.call(method, path + "?projectId=" + str(uuid.uuid4()), data, token=write,
                                        status=403), {"error":"You do not have access to this project"})
                self.assertEqual(c.call(method, path, data, token=write, scoped=True, status=403), DISABLED)
                self.assertIsNone(c.last_headers["WWW-Authenticate"])
        self.assertEqual([(r["method"], r["statusCode"], r["route"]) for r in reversed(self.events())], [
            ("POST", 403, "/api/organizations/:organizationId/status-pages"),
            ("PUT", 403, "/api/organizations/:organizationId/status-pages/:id"),
            ("DELETE", 403, "/api/organizations/:organizationId/status-pages/:id")])
        self.enable()
        for method, path, data in writes:
            self.assertEqual(c.call(method, path, data, token=read, scoped=True, status=403), SCOPE)
        self.assertEqual(self.listed(read), [page])
        self.assertEqual(self.listed(write), [page])
        self.assertEqual(c.call("GET", self.pages, token=read, scoped=True)["statusPages"], [page])
        for token in read, write:
            for method, path, data in [("POST", url + "/logo", PNG), ("POST", url + "/incidents", dict(title="Down")),
                                       ("GET", f"organizations/{self.org}/agent-activity", None),
                                       ("PUT", f"organizations/{self.org}/agent-access", dict(agentWriteEnabled=False))]:
                self.assertEqual(c.call(method, path, data, token=token, scoped=True, status=403), DASHBOARD)
            c.call("GET", url + "/incidents", token=token)
        self.assertEqual(len(self.events()), 3)
        self.enable(False)
        self.assertEqual(c.call("PUT", url, body, token=write, scoped=True, status=403), DISABLED)
        self.assertEqual(self.listed(), [page])
        self.assertEqual(self.events()[0]["statusCode"], 403)

    def test_agent_logins(self):
        c = self.c
        self.enable()
        def device(client):
            request = c.call("POST", "auth/device/authorize", dict(client_id=client), token="")
            c.call("POST", "device/approve", dict(user_code=request["user_code"]))
            return c.call("POST", "auth/token", dict(grant_type="urn:ietf:params:oauth:grant-type:device_code",
                          device_code=request["device_code"]), token="")["access_token"]
        read, write = device("traceway-cli"), device("traceway-cli-write")
        password = c.call("POST", "login", dict(REGISTRATION, scope="traceway:write"), token="")["token"]
        self.assertEqual(c.call("POST", self.pages, self.data, token=read, scoped=True, status=403), SCOPE)
        page = c.call("POST", self.pages, self.data, token=write, scoped=True, status=201)
        url = f"{self.pages}/{page['id']}"
        self.assertEqual(c.call("PUT", url, self.data, token=password, scoped=True, status=422), REQUIRED)
        page = c.call("PUT", url, dict(self.data, expectedUpdatedAt=page["updatedAt"]), token=password, scoped=True)
        self.assertEqual(self.listed(read), [page])
        self.assertEqual(c.call("DELETE", url, token=write, scoped=True), {"deleted":True})
        rows = self.events()
        self.assertEqual([(r["method"], r["statusCode"], r["credentialKind"]) for r in reversed(rows)],
            [("POST",201,"oauth"), ("PUT",422,"oauth"), ("PUT",200,"oauth"), ("DELETE",200,"oauth")])
        self.assertEqual([(r["credentialName"], r["credentialRef"]) for r in reversed(rows)],
                         [("", "traceway-cli-write")]*4)

    def test_agent_roles(self):
        c = self.c
        self.enable()
        second = c.call("POST", "projects", dict(name="Second",framework="opentelemetry"), scoped=True, status=201)
        emails = {}
        with closing(sqlite3.connect(c.directory / "traceway.db")) as db, db:
            for role in "admin", "user", "readonly":
                emails[role] = f"{role}@example.com"
                user = db.execute("""INSERT INTO users(name,email,password,created_at)
                    SELECT ?,?,password,? FROM users WHERE id=?""", (role,emails[role],iso(AT),self.owner)).lastrowid
                db.execute("""INSERT INTO organization_users(organization_id,user_id,role,created_at)
                              VALUES(?,?,?,?)""", (self.org,user,role,iso(AT)))
            outsider = db.execute("""INSERT INTO users(name,email,password,created_at)
                SELECT 'Out','out@example.com',password,? FROM users WHERE id=?""", (iso(AT),self.owner)).lastrowid
            org = db.execute("INSERT INTO organizations(name,timezone,created_at) SELECT 'Other',timezone,created_at FROM organizations").lastrowid
            db.execute("""INSERT INTO organization_users(organization_id,user_id,role,created_at)
                          VALUES(?,?,'owner',?)""", (org,outsider,iso(AT)))
        def token(email):
            session = c.call("POST", "login", dict(REGISTRATION,email=email), token="")["token"]
            return c.call("POST", "personal-access-tokens", dict(name="w",scope="write",expiresInDays=1),
                          token=session, status=201)["token"]
        admin = token(emails["admin"])
        page = c.call("POST", self.pages + "?projectId=" + second["id"], self.data, token=admin, status=201)
        url = f"{self.pages}/{page['id']}"
        for role in "user", "readonly":
            pat = token(emails[role])
            for method, path, data in [("POST", self.pages, dict(self.data, slug="second")),
                                       ("PUT", url, dict(self.data, expectedUpdatedAt=page["updatedAt"])),
                                       ("DELETE", url, None)]:
                self.assertEqual(c.call(method, path, data, token=pat, scoped=True, status=403),
                                 {"error":"Admin or owner access required"})
            self.assertEqual(c.call("GET", self.pages, token=pat)["statusPages"], [page])
        out = token("out@example.com")
        self.assertEqual(c.call("POST", self.pages, self.data, token=out, scoped=True, status=403),
                         {"error":"You do not have access to this project"})
        c.call("GET", self.pages, token=out, status=403)
        elsewhere = f"organizations/{org}/status-pages"
        self.assertEqual(c.call("POST", elsewhere, self.data, token=admin, scoped=True, status=403),
                         {"error":"projectId must belong to the organization in the request path"})
        self.assertEqual(c.call("POST", "organizations/x/status-pages", self.data, token=admin, scoped=True, status=403),
                         {"error":"projectId must belong to the organization in the request path"})
        self.assertEqual(c.call("POST", "organizations/x/status-pages", self.data, status=400),
                         {"error":"Invalid organization ID"})
        self.assertEqual(self.listed(), [page])
        statuses = [r["statusCode"] for r in self.events()]
        self.assertEqual(statuses.count(201), 1)
        self.assertEqual(c.call("DELETE", url + "?projectId=" + second["id"], token=admin), {"deleted":True})


class Status(unittest.TestCase):
    def test_history(self):
        c = self.enterContext(fresh())
        org = c.register()["organizations"][0]["id"]
        root = f"organizations/{org}/"
        def request(path, data=None, method=None, status=200):
            return c.call(method or ("GET" if data is None else "POST"), root+path, data, status=status)
        check = c.call("POST", "synthetics/checks", dict(name="Shop",checkType="http",intervalSeconds=3600,
            timeoutSeconds=3,enabled=False,failureThreshold=2,config=dict(url="https://example.invalid")),scoped=True,status=201)
        pages = "status-pages"
        data = dict(name=" Test ",slug="shop",isPublic=False,checkIds=[check["id"]],description="Desc")
        request(pages,dict(data,checkIds=[]),status=422)
        page = request(pages,data,status=201)
        page_keys = ["id","organizationId","slug","name","isPublic","checkIds","description","logoKey","customDomain","createdAt","updatedAt"]
        self.assertEqual(list(page),page_keys)
        request(pages,data,status=422)
        url = pages+"/"+str(page["id"])
        self.assertEqual(request(pages)["statusPages"][0]["name"],"Test")
        c.call("GET","status/shop",token="",status=404)
        request(url,dict(data,isPublic=True),"PUT")
        self.assertEqual(c.call("GET","status/shop/logo",token="",status=404),{"error":"Status page not found"})
        request(url+"/logo",b"<svg/>",status=422)
        png = b"\x89PNG\r\n\x1a\n"+bytes(256)
        request(url+"/logo",png)
        self.assertEqual(c.call("GET","status/shop/logo",token=""),png)
        self.assertEqual(c.call("GET","status/SHOP/logo",token=""),png)
        self.assertEqual(c.call("GET","status/SHOP",token="")["name"],"Test")
        for path in ["status/none/logo","status/x/logo"]:
            self.assertEqual(c.call("GET",path,token="",status=404),{"error":"Status page not found"})
        self.assertEqual(c.call("GET","status/none",token="",status=404),{"error":"Status page not found"})
        q = url+"/incidents"
        request(q,dict(title=""),status=422)
        incident = request(q,dict(title="Outage",message="Checking"),status=201)
        path = "incidents/"+str(incident["id"])
        updates = path+"/updates"
        request(path,dict(title="Shop offline"),"PUT")
        request(updates,dict(status="bad"),status=422)
        update = request(updates,dict(status="resolved",message="Fixed"),status=201)
        self.assertEqual(list(update),["id","incidentId","status","message","createdBy","createdAt"])
        self.assertIsNotNone(request(updates)["incident"]["resolvedAt"])
        self.assertEqual([list(request(updates)),list(request(updates)["updates"][0])],
                         [["incident","updates"],list(update)])
        history = request(q)
        self.assertEqual(list(history),["data","pagination","statusPage"])
        self.assertEqual(list(request(pages)["statusPages"][0]),page_keys)
        self.assertEqual(history["data"][0]["updatesCount"],2)
        self.assertEqual(request(q+"?page=0&pageSize=500")["pagination"],dict(page=1,pageSize=100,total=1,totalPages=1))
        self.assertEqual(request(q+"?page=-2&pageSize=0")["pagination"],dict(page=1,pageSize=25,total=1,totalPages=1))
        self.assertEqual(request("incidents")["incidents"][0]["title"],"Shop offline")
        self.assertEqual(request("overview/incidents",PAGE)["pagination"]["total"],1)
        found = lambda **filter: request("overview/incidents",dict(PAGE,**filter))["pagination"]["total"]
        self.assertEqual([found(search=text) for text in ["shop OFF"," test ","100%","_","nothing"]],[1,0,0,0,0])
        self.assertEqual(found(search="Test"),1,"the name of its status page")
        self.assertEqual([found(toDate="2020-01-01T00:00:00Z"),found(fromDate="2020-01-01T00:00:00Z")],[0,1])
        second = request(q,dict(title="Slow"),status=201)["id"]
        titles = lambda listed: [entry["title"] for entry in listed["data"]]
        self.assertEqual([titles(request(q+f"?page={n}&pageSize=1")) for n in [1,2,3]],[["Slow"],["Shop offline"],[]])
        both = request("overview/incidents",dict(pagination=dict(page=2,pageSize=1)))
        self.assertEqual((titles(both),both["pagination"]["total"]),(["Shop offline"],2))
        request("incidents/"+str(second),method="DELETE")
        self.assertEqual(request("overview/counts")["downMonitorsCount"],0)
        self.assertEqual(request("overview/monitors")["checks"][0]["projectName"],"Orders")
        public = c.call("GET","status/shop",token="")
        self.assertTrue(public["hasLogo"])
        entry, = public["pastIncidents"]
        self.assertEqual(list(public["checks"][0]),["name","checkType","status","uptimePct","days","incidents"])
        self.assertEqual(list(entry["updates"][0]),["status","message","createdAt"])
        self.assertEqual(entry["updates"][0]["message"],"Fixed")
        for key in ["id","errorMessage","projectId","checkId"]:
            self.assertNotIn(key,entry)
        self.assertNotIn("createdBy",entry["updates"][0])
        request(updates+"/"+str(update["id"]),method="DELETE")
        request(path,method="DELETE")
        self.assertEqual(c.call("GET","status/shop",token="")["pastIncidents"],[])
        request(url,method="DELETE")
        c.call("GET","status/shop",token="",status=404)

    def test_visitors_share_a_page(self):
        """An outage brings many of them, so the page is built once in 30 seconds, and after every change."""
        c = self.enterContext(fresh())
        root = f'organizations/{c.register()["organizations"][0]["id"]}/'
        check = dict(name="Shop", checkType="http", intervalSeconds=3600, timeoutSeconds=3, enabled=False,
                     failureThreshold=2, config=dict(url="https://example.invalid"))
        check = c.call("POST", "synthetics/checks", check, scoped=True, status=201)["id"]
        page = c.call("POST", root+"status-pages", dict(name="Shop", slug="shop", isPublic=True, checkIds=[check]), status=201)
        path = f'{root}status-pages/{page["id"]}'
        data = {key: page[key] for key in ("name", "slug", "isPublic", "checkIds")}
        def read(slug="shop", **kw):
            time.sleep(.002)
            return c.call("GET", "status/"+slug, token="", **kw)
        first = read()
        self.assertEqual([read(), read("SHOP")], [first]*2)
        self.assertEqual(c.last_headers["Content-Type"], "application/json")
        incident = c.call("POST", path+"/incidents", dict(title="Down", message="Looking"), status=201)["id"]
        incident = f"{root}incidents/{incident}"
        self.assertEqual(read()["pastIncidents"][0]["title"], "Down")
        c.call("PUT", incident, dict(title="Slow"))
        self.assertEqual(read()["pastIncidents"][0]["title"], "Slow")
        update = c.call("POST", incident+"/updates", dict(status="resolved", message="Fixed"), status=201)["id"]
        self.assertEqual(len(read()["pastIncidents"][0]["updates"]), 2)
        c.call("DELETE", f"{incident}/updates/{update}")
        self.assertEqual(len(read()["pastIncidents"][0]["updates"]), 1)
        c.call("DELETE", incident)
        self.assertEqual(read()["pastIncidents"], [])
        self.assertFalse(read()["hasLogo"])
        c.call("POST", path+"/logo", b"\x89PNG\r\n\x1a\n"+bytes(256))
        self.assertTrue(read()["hasLogo"])
        read("store", status=404)
        c.call("PUT", path, dict(data, slug="store"))
        read(status=404)
        self.assertEqual(read("store")["name"], "Shop")
        c.call("PUT", path, dict(data, slug="store", isPublic=False))
        read("store", status=404)
        c.call("PUT", path, dict(data, slug="store"))
        read("store")
        c.call("DELETE", path)
        read("store", status=404)


if __name__ == "__main__":
    unittest.main()
