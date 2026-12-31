from contextlib import closing
import sqlite3
import statistics
import sys
import time
import unittest

from server import AT, REGISTRATION, fresh, iso


class Members(unittest.TestCase):
    def setUp(self):
        self.c = self.enterContext(fresh())
        owner = self.c.register()
        self.owner = owner["user"]["id"]
        org = owner["organizations"][0]["id"]
        self.root = f"organizations/{org}"
        self.members = self.root + "/members"
        email = "other@example.com"
        with closing(sqlite3.connect(self.c.directory / "traceway.db")) as db, db:
            user = db.execute("""INSERT INTO users(name,email,password,created_at)
                SELECT 'Other',?,password,? FROM users WHERE id=?""",
                (email,iso(AT),self.owner)).lastrowid
            db.execute("""INSERT INTO organization_users(organization_id,user_id,role,created_at)
                          VALUES(?,?,'readonly',?)""", (org,user,iso(AT)))
        self.other = self.c.call("POST", "login", dict(REGISTRATION,email=email))["token"]
        self.member = f"{self.members}/{user}"
        self.roles = self.member + "/project-roles"
        self.override = self.roles + "/" + self.c.project

    def test_roles(self):
        def project():
            row, = self.c.call("GET", "projects", token=self.other)
            return row
        self.c.call("GET", self.members, token=self.other, status=403)
        self.assertEqual(len(self.c.call("GET", self.members)), 2)
        self.assertEqual(project()["token"], "read-only-hidden-token")
        self.c.call("PUT", self.override, dict(role="user"))
        self.assertEqual(project()["token"], self.c.ingest)
        self.c.call("POST", "projects", dict(name="Other", framework="gin"),
                    token=self.other, scoped=True, status=403)
        self.c.call("PUT", self.override, dict(role="readonly"))
        self.c.call("PUT", self.member, dict(role="admin"))
        self.assertEqual(project()["role"], "admin")
        self.c.call("PUT", self.override, dict(role="user"), status=422)
        self.c.call("PUT", self.member, dict(role="user"))
        self.assertEqual(project()["role"], "readonly")
        self.c.call("PUT", self.override, dict(role="default"))
        self.assertEqual(project()["role"], "user")
        row, = self.c.call("GET", self.roles)["projectRoles"]
        self.assertIsNone(row["role"])
        self.c.call("PUT", self.member, dict(role="owner"), status=400)
        self.c.call("PUT", self.members + "/" + str(self.owner), dict(role="user"), status=403)
        self.c.call("PUT", self.members + "/999", dict(role="user"), status=404)

    def test_audit(self):
        path = self.root + "/agent-activity"
        token = self.c.call("POST", "personal-access-tokens",
                            dict(name="agent",scope="write",expiresInDays=1), status=201)
        def change(status):
            self.c.call("POST", "endpoints/slow", dict(endpoint="GET /",offsetMs=100),
                        token=token["token"], scoped=True, status=status)
        self.assertEqual(self.c.call("GET", path)["data"], [])
        change(403)
        self.c.call("PUT", self.root + "/agent-access", dict(agentWriteEnabled=True))
        change(200)
        result = self.c.call("GET", path + "?pageSize=500")
        self.assertEqual(result["pagination"], dict(page=1,pageSize=100,total=2,totalPages=1))
        self.assertEqual([r["statusCode"] for r in result["data"]], [200,403])
        row, = self.c.call("GET", path + "?page=2&pageSize=1")["data"]
        self.assertEqual(row["credentialRef"], token["id"])
        self.assertEqual(row["credentialName"], "agent")
        self.assertEqual(row["route"], "/api/endpoints/slow")
        self.c.call("GET", path, token=token["token"], status=403)
        self.c.call("GET", path, token=self.other, status=403)

    def bench(self):
        samples = []
        for _ in range(110):
            start = time.perf_counter_ns()
            self.c.call("GET", self.members)
            samples.append((time.perf_counter_ns()-start)/1000)
        print(statistics.median(samples[10:]), sorted(samples[10:])[94])


if __name__ == "__main__":
    if "--bench" in sys.argv:
        Members("bench").debug()
    else:
        unittest.main()
