"""Shared setup for the route check suites, which ask every route for each status it answers with."""
from contextlib import closing
import sqlite3
import unittest

from server import AT, REGISTRATION, fresh, iso

MISSING = "00000000-0000-4000-8000-000000000000"


class Checks(unittest.TestCase):
    settings = {}

    def setUp(self):
        self.c = self.enterContext(fresh(**self.settings))
        self.owner = self.c.register()
        self.org = self.owner["organizations"][0]["id"]
        self.root = f"organizations/{self.org}"
        self.wrong = []
        self.addCleanup(lambda: self.assertEqual(self.wrong, []))

    def ask(self, method, path, body=None, *, status, **options):
        """Send one request. A wrong status is reported when the test ends, so the requests after it still run."""
        try:
            return self.c.call(method, path, body, status=status, **options)
        except AssertionError as error:
            self.wrong.append(str(error))

    def database(self):
        return closing(sqlite3.connect(self.c.directory / "traceway.db"))

    def member(self, role, email="other@example.com"):
        """Add a user with this organization role and return their dashboard token."""
        with self.database() as db, db:
            user = db.execute("""INSERT INTO users(name,email,password,created_at)
                SELECT 'Other',?,password,? FROM users WHERE id=?""",
                (email, iso(AT), self.owner["user"]["id"])).lastrowid
            db.execute("""INSERT INTO organization_users(organization_id,user_id,role,created_at)
                          VALUES(?,?,?,?)""", (self.org, user, role, iso(AT)))
        return self.c.call("POST", "login", dict(REGISTRATION, email=email))["token"]

    def outsider(self):
        """Register a second organization on the same server and return its bundle."""
        token, project = self.c.token, self.c.project
        with self.database() as db, db:
            user = db.execute("""INSERT INTO users(name,email,password,created_at)
                SELECT 'Outsider','outsider@example.com',password,? FROM users WHERE id=?""",
                (iso(AT), self.owner["user"]["id"])).lastrowid
            org = db.execute("INSERT INTO organizations(name,timezone,created_at) VALUES('Other','UTC',?)",
                             (iso(AT),)).lastrowid
            db.execute("""INSERT INTO organization_users(organization_id,user_id,role,created_at)
                          VALUES(?,?,'owner',?)""", (org, user, iso(AT)))
        bundle = self.c.call("POST", "login", dict(REGISTRATION, email="outsider@example.com"))
        self.c.token, self.c.project = token, project
        return bundle
