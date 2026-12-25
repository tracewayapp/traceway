"""Answers of the account, invitation, member and consent handlers that no other suite asks for."""
import base64
import hashlib
import hmac
import json
import time
import unittest
from urllib.parse import urlencode

from checks import Checks
from server import AT, fresh, iso

SECRET = "checks-accounts-signing-key-0123456789abcdef"
JOIN = dict(name="Guest", password="testing-123")
SETUP = dict(organizationName="Second", timezone="UTC")


def session(user, email="ghost@example.com"):
    """A dashboard session signed with SECRET for a user id the server never issued."""
    def encode(data):
        return base64.urlsafe_b64encode(data).rstrip(b"=")
    now = int(time.time())
    claims = dict(userId=user, email=email, exp=now + 7 * 86400, iat=now, nbf=now)
    signed = encode(b'{"alg":"HS256","typ":"JWT"}') + b"." + encode(json.dumps(claims).encode())
    return (signed + b"." + encode(hmac.digest(SECRET.encode(), signed, hashlib.sha256))).decode()


class Accounts(Checks):
    def invite(self, email, role="user"):
        self.c.call("POST", f"{self.root}/invitations", dict(email=email, role=role), status=201)
        with self.database() as db:
            return db.execute("SELECT id,token FROM invitations WHERE email=?", (email,)).fetchone()

    def change(self, statement, *values):
        with self.database() as db, db:
            return db.execute(statement, values).lastrowid

    def used(self, invitation):
        self.change("UPDATE invitations SET status='accepted' WHERE id=?", invitation)

    def expired(self, invitation):
        self.change("UPDATE invitations SET status='pending',expires_at='2000'||substr(expires_at,5) WHERE id=?",
                    invitation)

    def user(self, email):
        return self.change("""INSERT INTO users(name,email,password,created_at)
            SELECT 'Other',?,password,? FROM users WHERE id=?""", email, iso(AT), self.owner["user"]["id"])


class Invitations(Accounts):
    def test_invite_and_revoke(self):
        invitations = f"{self.root}/invitations"
        for body in (b"{", {}, dict(email="a@example.com"), dict(email="nobody", role="user"),
                     dict(email="a@example.com", role="owner")):
            self.ask("POST", invitations, body, status=400)
        self.ask("DELETE", f"{invitations}/first", status=400)
        self.ask("DELETE", f"{invitations}/999999", status=404)
        other = self.outsider()["organizations"][0]["id"]
        foreign = self.change("""INSERT INTO invitations(organization_id,email,role,token,invited_by,status,expires_at,created_at)
            SELECT ?,'far@example.com','user','far',id,'pending',?,? FROM users WHERE email='outsider@example.com'""",
            other, iso(AT + 86400), iso(AT))
        self.ask("DELETE", f"{invitations}/{foreign}", status=403)
        accepted, _ = self.invite("used@example.com")
        self.used(accepted)
        self.ask("DELETE", f"{invitations}/{accepted}", status=409)

    def test_accept_as_new_user(self):
        used, late, taken = (self.invite(f"{name}@example.com") for name in ("used", "late", "taken"))
        self.used(used[0])
        self.expired(late[0])
        self.user("taken@example.com")
        self.ask("POST", f"invitations/{used[1]}/accept", JOIN, status=410, token="")
        self.ask("POST", f"invitations/{late[1]}/accept", JOIN, status=410, token="")
        self.ask("POST", f"invitations/{taken[1]}/accept", JOIN, status=409, token="")

    def test_accept_as_existing_user(self):
        used, late, mine = (self.invite(f"{name}@example.com") for name in ("used", "late", "other"))
        self.used(used[0])
        self.expired(late[0])
        member = self.member("user")
        self.ask("POST", "invitations/unknown/accept-existing", status=404)
        self.ask("POST", f"invitations/{used[1]}/accept-existing", status=410)
        self.ask("POST", f"invitations/{late[1]}/accept-existing", status=410)
        self.ask("POST", f"invitations/{mine[1]}/accept-existing", status=409, token=member)

    def test_accept_mine(self):
        invitation, _ = self.invite("other@example.com")
        member = self.member("user")
        accept = f"me/invitations/{invitation}/accept"
        self.ask("POST", "me/invitations/first/accept", status=400)
        self.ask("POST", "me/invitations/999999/accept", status=404)
        self.ask("POST", accept, status=404)
        self.ask("POST", accept, status=404, token=member)
        self.change("UPDATE users SET email_verified_at=? WHERE email='other@example.com'", iso(AT))
        self.ask("POST", accept, status=409, token=member)
        self.used(invitation)
        self.ask("POST", accept, status=410, token=member)
        self.expired(invitation)
        self.ask("POST", accept, status=410, token=member)

    def test_deleted_user(self):
        invitation, _ = self.invite("other@example.com")
        member = self.member("user")
        self.change("DELETE FROM users WHERE email='other@example.com'")
        self.ask("GET", "me/invitations", status=401, token=member)
        self.ask("POST", f"me/invitations/{invitation}/accept", status=401, token=member)
        self.ask("GET", "me/login-bundle", status=401, token=member)
        self.ask("POST", "auth/finish-setup", SETUP, status=401, token=member)


class Organizations(Accounts):
    def test_members(self):
        members = f"{self.root}/members"
        self.ask("DELETE", f"{members}/first", status=400)
        self.ask("DELETE", f"{members}/999999", status=404)
        self.ask("GET", f"{members}/first/project-roles", status=400)
        self.ask("GET", f"{members}/999999/project-roles", status=404)

    def test_organization(self):
        for body in (b"{", {}, dict(timezone="UTC")):
            self.ask("POST", "organizations", body, status=400)
        for body in (dict(SETUP, projectName="Orders"), dict(SETUP, framework="opentelemetry")):
            self.ask("POST", "auth/finish-setup", body, status=400)
        self.change("DELETE FROM organizations WHERE id=?", self.org)
        self.ask("GET", f"{self.root}/settings", status=404)

    def test_token(self):
        for body in (b"{", dict(name="Laptop", expiresInDays="soon")):
            self.ask("POST", "personal-access-tokens", body, status=400)


class Ghost(Accounts):
    settings = {"JWT_SECRET": SECRET}

    def test_session_without_user(self):
        ghost = session(0)
        self.ask("GET", "me/preferences", status=401, token=ghost)
        self.ask("PUT", "me/preferences/span-viewer", dict(layout="tree"), status=401, token=ghost)
        self.ask("PUT", "me/preferences/language", dict(locale=""), status=401, token=ghost)
        self.ask("GET", "me/login-bundle", status=401, token=ghost)
        self.ask("GET", "me/invitations", status=401, token=ghost)
        self.ask("POST", "auth/finish-setup", SETUP, status=401, token=ghost)


class PasswordLoginOff(Checks):
    def setUp(self):
        self.c = self.enterContext(fresh(DISABLE_PASSWORD_LOGIN="true"))
        self.wrong = []
        self.addCleanup(lambda: self.assertEqual(self.wrong, []))

    def test_refused(self):
        password = dict(password="testing-456")
        for method, path, body in (("POST", "login", dict(email="owner@example.com", password="testing-123")),
                                   ("POST", "login", b"{"),
                                   ("POST", "register", None),
                                   ("POST", "forgot-password", dict(email="owner@example.com")),
                                   ("GET", "password-reset/unknown", None),
                                   ("POST", "password-reset/unknown", password)):
            self.ask(method, path, body, status=403, token="")


class Consent(Accounts):
    def start(self):
        return self.c.call("POST", "auth/device/authorize", dict(client_id="traceway-cli"), token="")

    def late(self, request):
        self.change("UPDATE device_authorizations SET expires_at='2000'||substr(expires_at,5) WHERE user_code=?",
                    request["user_code"])

    def test_client(self):
        self.ask("GET", "oauth/client", status=400)
        self.ask("GET", "oauth/client?client_id=unknown", status=404)
        client = self.c.call("POST", "oauth/register", dict(client_name="Local", redirect_uris=["https://app.example/cb"]),
                             token="", status=201)["client_id"]
        for body in (b"{", {}, dict(client_id="unknown", redirect_uri="https://app.example/cb"),
                     dict(client_id=client), dict(client_id=client, redirect_uri="https://other.example/cb")):
            self.ask("POST", "oauth/deny", body, status=400)
        for body, error in ((dict(client_id="unknown", extra=1), "invalid_client"), (dict(client_id="unknown", state=1), "invalid_request"),
                            (dict(client_id=client, redirect_uri="https://other.example/cb"), "invalid_redirect_uri")):
            self.assertEqual(self.ask("POST", "oauth/deny", body, status=400), {"error": error})

    def test_device(self):
        request = self.start()
        code = dict(user_code=request["user_code"])
        self.ask("GET", "device", status=400)
        for action in ("approve", "deny"):
            for body in (b"{", {}, dict(user_code="")):
                self.ask("POST", f"device/{action}", body, status=400)
            self.ask("POST", f"device/{action}", dict(user_code="ZZZZ-ZZZZ"), status=404)
        self.late(request)
        self.ask("GET", "device?user_code=" + request["user_code"], status=410)
        self.ask("POST", "device/approve", code, status=410)
        self.ask("POST", "device/deny", code, status=410)
        settled = dict(user_code=self.start()["user_code"])
        self.ask("POST", "device/deny", settled, status=200)
        self.ask("POST", "device/deny", settled, status=404)
        self.ask("POST", "device/approve", settled, status=404)

    def test_connections(self):
        none = self.ask("GET", "me/agent-connections", status=200)
        request = self.start()
        self.c.call("POST", "device/approve", dict(user_code=request["user_code"]))
        self.c.call("POST", "auth/token", urlencode(dict(
            grant_type="urn:ietf:params:oauth:grant-type:device_code", device_code=request["device_code"],
            client_id="traceway-cli")).encode(), token="", headers={"Content-Type": "application/x-www-form-urlencoded"})
        connections = self.ask("GET", "me/agent-connections", status=200)
        self.assertEqual((none, len(connections or [])), ([], 1))


if __name__ == "__main__":
    unittest.main()
