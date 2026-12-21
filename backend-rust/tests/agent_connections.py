"""Agent logins of the signed-in account, one row per refresh token family."""
from contextlib import closing
import base64
import hashlib
import re
import sqlite3
import unittest
from urllib.parse import parse_qs, urlencode, urlsplit

from server import AT, REGISTRATION, fresh, iso

PATH = "me/agent-connections"
REFUSED = {"error":"This endpoint is not available to personal access tokens, the CLI, or MCP clients. Use the Traceway dashboard."}
STAMP = re.compile(r"\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(\.\d{0,8}[1-9])?Z")


class Connections(unittest.TestCase):
    def setUp(self):
        self.c = self.enterContext(fresh())
        owner = self.c.register()
        self.owner = owner["user"]["id"]
        self.org = owner["organizations"][0]["id"]

    def database(self):
        return closing(sqlite3.connect(self.c.directory / "traceway.db"))

    def device(self, client="traceway-cli", token=None):
        c = self.c
        request = c.call("POST", "auth/device/authorize", dict(client_id=client), token="")
        c.call("POST", "device/approve", dict(user_code=request["user_code"]), token=token)
        return c.call("POST", "auth/token", urlencode(dict(
            grant_type="urn:ietf:params:oauth:grant-type:device_code",
            device_code=request["device_code"])).encode(), token="",
            headers={"Content-Type":"application/x-www-form-urlencoded"})

    def password(self, scope, **overrides):
        return self.c.call("POST", "login", dict(REGISTRATION, scope=scope, **overrides), token="")

    def refresh(self, token, status=200):
        return self.c.call("POST", "auth/token", dict(grant_type="refresh_token", refresh_token=token),
                           token="", status=status)

    def rows(self, token=None):
        rows = self.c.call("GET", PATH, token=token)
        for row in rows:
            self.assertEqual(set(row), {"id","clientId","clientName","scope","lastActiveAt"})
            self.assertRegex(row["id"], "^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$")
            self.assertTrue(STAMP.fullmatch(row["lastActiveAt"]), row["lastActiveAt"])
        self.assertEqual(rows, sorted(rows, key=lambda r: r["lastActiveAt"], reverse=True))
        return rows

    def summary(self, token=None):
        return [(r["clientId"], r["clientName"], r["scope"]) for r in self.rows(token)]

    def test_empty(self):
        self.assertEqual(self.c.call("GET", PATH), [])
        self.c.conn.request("GET", "/api/" + PATH, headers={"Authorization":"Bearer " + self.c.token})
        reply = self.c.conn.getresponse()
        self.assertEqual((reply.status, reply.read().strip()), (200, b"[]"))
        self.assertEqual(self.c.call("GET", PATH + "?projectId=" + self.c.project), [])
        self.c.call("GET", PATH, token="", status=401)
        self.c.call("GET", PATH, token="invalid", status=401)
        self.c.call("DELETE", PATH, status=404)
        self.c.call("POST", "login", REGISTRATION, token="")
        self.assertEqual(self.c.call("GET", PATH), [])

    def test_device_login(self):
        read = self.device()
        self.assertEqual(self.summary(), [("traceway-cli","","traceway:read")])
        self.device("traceway-mcp")
        write = self.device("traceway-cli-write")
        pending = self.c.call("POST", "auth/device/authorize", dict(client_id="traceway-cli"), token="")
        denied = self.c.call("POST", "auth/device/authorize", dict(client_id="traceway-cli"), token="")
        self.c.call("POST", "device/deny", dict(user_code=denied["user_code"]))
        self.assertEqual(self.summary(), [("traceway-cli-write","","traceway:write"),
            ("traceway-mcp","","traceway:read"), ("traceway-cli","","traceway:read")])
        self.assertEqual(len({r["id"] for r in self.rows()}), 3)
        for reply in read, write:
            self.assertEqual(self.c.call("GET", PATH, token=reply["access_token"], status=403), REFUSED)
            self.assertEqual(self.c.call("GET", PATH, token=reply["access_token"], scoped=True, status=403), REFUSED)
        self.c.call("PUT", f"organizations/{self.org}/agent-access", dict(agentWriteEnabled=True))
        self.assertEqual(self.c.call("GET", PATH, token=write["access_token"], scoped=True, status=403), REFUSED)
        self.assertEqual(len(self.rows()), 3)
        self.assertTrue(pending["device_code"])

    def test_password_login(self):
        self.password("traceway:read")
        write = self.password("traceway:write")
        self.assertEqual(self.summary(), [("traceway-cli-write","","traceway:write"),
                                          ("traceway-cli","","traceway:read")])
        self.assertEqual(self.c.call("GET", PATH, token=write["token"], status=403), REFUSED)
        self.c.call("POST", "login", dict(REGISTRATION, scope="admin"), token="", status=400)
        self.c.call("POST", "login", dict(REGISTRATION, password="wrong-password", scope="traceway:read"),
                    token="", status=401)
        self.assertEqual(len(self.rows()), 2)

    def test_rotation(self):
        first = self.password("traceway:write")
        before, = self.rows()
        second = self.refresh(first["refreshToken"])
        after, = self.rows()
        self.assertEqual(after["id"], before["id"])
        self.assertEqual((after["clientId"], after["scope"]), ("traceway-cli-write","traceway:write"))
        self.assertGreater(after["lastActiveAt"], before["lastActiveAt"])
        third = self.refresh(second["refresh_token"])
        self.assertEqual([r["id"] for r in self.rows()], [before["id"]])
        other = self.device()
        newest, oldest = self.rows()
        self.assertEqual((newest["clientId"], oldest["id"]), ("traceway-cli", before["id"]))
        self.refresh(third["refresh_token"])
        self.assertEqual([r["id"] for r in self.rows()], [before["id"], newest["id"]])
        self.refresh(other["refresh_token"])
        self.assertEqual([r["id"] for r in self.rows()], [newest["id"], before["id"]])

    def test_reuse_revokes(self):
        first = self.password("traceway:read")
        self.device("traceway-mcp")
        with self.database() as db, db:
            db.execute("UPDATE refresh_tokens SET used_at=? WHERE used_at IS NOT NULL", (iso(AT),))
        self.refresh(first["refreshToken"])
        with self.database() as db, db:
            db.execute("UPDATE refresh_tokens SET used_at=? WHERE used_at IS NOT NULL", (iso(AT),))
        self.assertEqual(len(self.rows()), 2)
        self.assertEqual(self.refresh(first["refreshToken"], 400)["error"], "invalid_grant")
        self.assertEqual(self.summary(), [("traceway-mcp","","traceway:read")])

    def test_logout(self):
        first = self.password("traceway:read")
        second = self.device("traceway-cli-write")
        rotated = self.refresh(first["refreshToken"])
        self.assertEqual(len(self.rows()), 2)
        self.c.call("POST", "auth/logout", dict(refresh_token=rotated["refresh_token"]), token="")
        self.assertEqual(self.summary(), [("traceway-cli-write","","traceway:write")])
        self.c.call("POST", "auth/logout", dict(refresh_token=rotated["refresh_token"]), token="")
        self.c.call("POST", "auth/logout", dict(refresh_token="unknown"), token="")
        self.assertEqual(len(self.rows()), 1)
        self.c.call("POST", "auth/logout", dict(refresh_token=second["refresh_token"]), token="")
        self.assertEqual(self.rows(), [])
        self.assertEqual(self.refresh(second["refresh_token"], 400)["error"], "invalid_grant")

    def test_expired(self):
        self.password("traceway:read")
        self.device("traceway-mcp")
        kept, expired = self.rows()
        with self.database() as db, db:
            db.execute("UPDATE refresh_tokens SET expires_at='2020-01-01T00:00:00.000000000Z' WHERE family_id=?",
                       (expired["id"],))
        self.assertEqual(self.rows(), [kept])
        with self.database() as db, db:
            db.execute("UPDATE refresh_tokens SET expires_at='2020-01-01T00:00:00.000000000Z'")
        self.assertEqual(self.rows(), [])

    def test_stored_time(self):
        self.password("traceway:read")
        for stored, shown in [("2026-03-04T05:06:07.000000000Z","2026-03-04T05:06:07Z"),
                              ("2026-03-04T05:06:07.120000000Z","2026-03-04T05:06:07.12Z"),
                              ("2026-03-04T05:06:07.123456000Z","2026-03-04T05:06:07.123456Z"),
                              ("2026-03-04T05:06:07.123456789Z","2026-03-04T05:06:07.123456789Z"),
                              ("2026-03-04T05:06:07.100000010Z","2026-03-04T05:06:07.10000001Z")]:
            with self.database() as db, db:
                db.execute("UPDATE refresh_tokens SET created_at=?", (stored,))
            row, = self.rows()
            self.assertEqual(row["lastActiveAt"], shown)

    def test_personal_access_tokens(self):
        self.c.call("PUT", f"organizations/{self.org}/agent-access", dict(agentWriteEnabled=True))
        for scope in "read", "write":
            token = self.c.call("POST", "personal-access-tokens", dict(name=scope,scope=scope,expiresInDays=1),
                                status=201)["token"]
            self.assertEqual(self.c.call("GET", PATH, token=token, status=403), REFUSED)
            self.assertEqual(self.c.call("GET", PATH, token=token, scoped=True, status=403), REFUSED)
            self.c.call("GET", "personal-access-tokens", token=token)
        self.assertEqual(self.rows(), [])

    def test_registered_client(self):
        c = self.c
        client = c.call("POST", "oauth/register", dict(client_name=" Local agent ",
                        redirect_uris=["http://localhost/cb"]), token="", status=201)["client_id"]
        verifier = "x"*60
        challenge = base64.urlsafe_b64encode(hashlib.sha256(verifier.encode()).digest()).decode().rstrip("=")
        uri = "http://localhost:41312/cb"
        def login(scope):
            target = c.call("POST", "oauth/approve", dict(client_id=client,redirect_uri=uri,code_challenge=challenge,
                            code_challenge_method="S256",state="s",scope=scope))["redirectTo"]
            code, = parse_qs(urlsplit(target).query)["code"]
            return c.call("POST", "auth/token", dict(grant_type="authorization_code",code=code,
                          code_verifier=verifier,client_id=client,redirect_uri=uri), token="")
        tokens = login("traceway:write")
        self.assertEqual(self.summary(), [(client,"Local agent","traceway:write")])
        self.assertEqual(c.call("GET", PATH, token=tokens["access_token"], status=403), REFUSED)
        unused = c.call("POST", "oauth/approve", dict(client_id=client,redirect_uri=uri,code_challenge=challenge,
                        code_challenge_method="S256",state="s"))
        self.assertIn("code=", unused["redirectTo"])
        self.assertEqual(len(self.rows()), 1)
        login("")
        self.device()
        self.refresh(tokens["refresh_token"])
        self.assertEqual(self.summary(), [(client,"Local agent","traceway:write"),
            ("traceway-cli","","traceway:read"), (client,"Local agent","traceway:read")])
        with self.database() as db, db:
            db.execute("DELETE FROM oauth_clients")
        self.assertEqual([r[1] for r in self.summary()], ["","",""])

    def test_other_users(self):
        c = self.c
        email = "other@example.com"
        with self.database() as db, db:
            user = db.execute("""INSERT INTO users(name,email,password,created_at)
                SELECT 'Other',?,password,? FROM users WHERE id=?""", (email,iso(AT),self.owner)).lastrowid
            db.execute("""INSERT INTO organization_users(organization_id,user_id,role,created_at)
                          VALUES(?,?,'admin',?)""", (self.org,user,iso(AT)))
        other = c.call("POST", "login", dict(REGISTRATION,email=email), token="")["token"]
        self.assertEqual(self.rows(other), [])
        self.password("traceway:write")
        mine = self.rows()
        self.assertEqual(self.rows(other), [])
        self.device("traceway-mcp", other)
        self.password("traceway:read", email=email)
        self.assertEqual(self.summary(other), [("traceway-cli","","traceway:read"),
                                               ("traceway-mcp","","traceway:read")])
        self.assertEqual(self.rows(), mine)
        with self.database() as db, db:
            db.execute("UPDATE refresh_tokens SET revoked=true WHERE user_id=?", (user,))
        self.assertEqual(self.rows(other), [])
        self.assertEqual(self.rows(), mine)


if __name__ == "__main__":
    unittest.main()
