"""Server, auth and startup behavior shared with the Go server."""
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
from http.client import HTTPConnection
import json
import os
import socket
import sqlite3
import tempfile
import threading
import time
import unittest

from server import AT, REGISTRATION, fresh, iso


def ipv6_loopback():
    try:
        with socket.socket(socket.AF_INET6) as s:
            s.bind(("::1", 0))
        return True
    except OSError:
        return False


def form(c, path, fields):
    from urllib.parse import urlencode
    c.conn.request("POST", "/api/" + path, urlencode(fields),
                   {"Content-Type": "application/x-www-form-urlencoded"})
    r = c.conn.getresponse()
    return r.status, json.loads(r.read() or b"null")


class ParityOps(unittest.TestCase):
    @unittest.skipUnless(ipv6_loopback(), "no IPv6 loopback")
    def test_listens_on_both_address_families(self):
        c = self.enterContext(fresh())
        port = c.conn.port
        for host in ("127.0.0.1", "::1"):
            conn = HTTPConnection(host, port, timeout=5)
            conn.request("GET", "/health")
            r = conn.getresponse()
            self.assertEqual((r.status, r.read()), (200, b"OK"), host)
            conn.close()

    def test_registration_requires_a_captcha_when_turnstile_is_on(self):
        c = self.enterContext(fresh(TURNSTILE_SECRET_KEY="1x0000000000000000000000000000000AA"))
        bad = dict(REGISTRATION, name="")
        self.assertEqual(c.call("POST", "register", bad, status=400), dict(error="Invalid request body"))
        self.assertEqual(c.call("POST", "register", REGISTRATION, status=400),
                         dict(error="captcha verification required"))
        self.assertFalse(c.call("GET", "has-organizations")["hasOrganizations"])

    def test_organization_settings_errors(self):
        c = self.enterContext(fresh())
        org = c.register()["organizations"][0]["id"]
        path = f"organizations/{org}/agent-access"
        self.assertEqual(c.call("PUT", path, {}, status=422), dict(error="agentWriteEnabled is required"))
        self.assertEqual(c.call("PUT", path, dict(agentWriteEnabled=None), status=422),
                         dict(error="agentWriteEnabled is required"))
        self.assertEqual(c.call("PUT", path, dict(agentWriteEnabled="yes"), status=400),
                         dict(error="Invalid request"))
        self.assertEqual(c.call("PUT", path, dict(agentWriteEnabled=True)), dict(agentWriteEnabled=True))
        settings = f"organizations/{org}/settings"
        self.assertEqual(c.call("PUT", settings, {}, status=400), dict(error="Invalid request"))
        self.assertEqual(c.call("PUT", settings, dict(timezone="Mars/Base"), status=400),
                         dict(error="Invalid timezone"))

    def test_member_errors(self):
        c = self.enterContext(fresh())
        owner = c.register()
        org = owner["organizations"][0]["id"]
        members = f"organizations/{org}/members"
        with closing(sqlite3.connect(c.directory / "traceway.db")) as db, db:
            ids = []
            for email, role in (("admin@example.com", "admin"), ("peer@example.com", "admin")):
                user = db.execute("""INSERT INTO users(name,email,password,created_at)
                    SELECT 'Other',?,password,? FROM users WHERE id=?""",
                    (email, iso(AT), owner["user"]["id"])).lastrowid
                db.execute("""INSERT INTO organization_users(organization_id,user_id,role,created_at)
                              VALUES(?,?,?,?)""", (org, user, role, iso(AT)))
                ids.append(user)
        admin = c.call("POST", "login", dict(REGISTRATION, email="admin@example.com"))["token"]
        me = f"{members}/{owner['user']['id']}"
        self.assertEqual(c.call("DELETE", me, status=403),
                         dict(error="Cannot remove yourself from the organization"))
        self.assertEqual(c.call("DELETE", me, token=admin, status=403),
                         dict(error="Cannot remove the owner from the organization"))
        self.assertEqual(c.call("DELETE", f"{members}/{ids[1]}", token=admin, status=403),
                         dict(error="Cannot remove a member with the same role"))
        self.assertEqual(c.call("PUT", f"{members}/999", dict(role="nope"), status=400),
                         dict(error="Invalid request body"))
        self.assertEqual(c.call("PUT", f"{members}/999/project-roles/{c.project}", dict(role="user"),
                                status=404), dict(error="User is not a member of this organization"))
        self.assertEqual(c.call("PUT", f"{members}/{ids[0]}/project-roles/" + "0" * 32, dict(role="user"),
                                status=404), dict(error="Project not found in this organization"))
        self.assertEqual(c.call("PUT", f"{members}/{ids[0]}/project-roles/{c.project}", dict(role="x"),
                                status=400), dict(error="Invalid request body"))

    def test_invitation_body_is_checked_before_the_invitation(self):
        c = self.enterContext(fresh())
        c.register()
        c.token = ""
        self.assertEqual(c.call("POST", "invitations/missing/accept", {}, status=400),
                         dict(error="Invalid request body"))
        self.assertEqual(c.call("POST", "invitations/missing/accept", dict(name="N", password="short"),
                                status=400), dict(error="Invalid request body"))
        self.assertEqual(c.call("POST", "invitations/missing/accept", dict(name="N", password="long-enough"),
                                status=404), dict(error="Invitation not found"))

    def test_personal_access_token_use_is_recorded(self):
        c = self.enterContext(fresh())
        c.register()
        pat = c.call("POST", "personal-access-tokens", dict(name="cli"), status=201)
        (row,) = c.call("GET", "personal-access-tokens")
        self.assertIsNone(row.get("lastUsedAt"))
        c.call("GET", "projects", token=pat["token"])
        for _ in range(50):
            (row,) = c.call("GET", "personal-access-tokens")
            if row.get("lastUsedAt"):
                break
            time.sleep(.1)
        self.assertTrue(row.get("lastUsedAt"))

    def test_concurrent_refreshes_rotate_once(self):
        c = self.enterContext(fresh())
        c.register()
        login = c.call("POST", "login", dict(email=REGISTRATION["email"], password=REGISTRATION["password"],
                                             scope="traceway:read"))
        refresh = login["refreshToken"]
        port = c.conn.port

        def rotate(_):
            conn = HTTPConnection("127.0.0.1", port, timeout=10)
            conn.request("POST", "/api/auth/token",
                         json.dumps(dict(grant_type="refresh_token", refresh_token=refresh)),
                         {"Content-Type": "application/json"})
            r = conn.getresponse()
            body = json.loads(r.read())
            conn.close()
            return r.status, body.get("refresh_token")
        with ThreadPoolExecutor(8) as pool:
            results = list(pool.map(rotate, range(8)))
        issued = {token for status, token in results if status == 200}
        self.assertEqual(len(issued), 1, results)
        rotated = issued.pop()
        status, _ = form(c, "auth/token", dict(grant_type="refresh_token", refresh_token=rotated))
        self.assertEqual(status, 200)
        c.call("POST", "auth/logout", dict(refresh_token=rotated))
        status, body = form(c, "auth/token", dict(grant_type="refresh_token", refresh_token=rotated))
        self.assertEqual((status, body["error"]), (400, "invalid_grant"))

    def test_systemd_notifications(self):
        with tempfile.TemporaryDirectory() as d:
            path = os.path.join(d, "notify")
            sock = socket.socket(socket.AF_UNIX, socket.SOCK_DGRAM)
            sock.bind(path)
            sock.settimeout(10)
            self.addCleanup(sock.close)
            seen = []
            with fresh(NOTIFY_SOCKET=path, WATCHDOG_USEC="1000000"):
                deadline = time.time() + 10
                while not {"READY=1", "WATCHDOG=1"} <= set(seen) and time.time() < deadline:
                    seen.append(sock.recv(256).decode())
            self.assertTrue(seen[0].startswith("EXTEND_TIMEOUT_USEC="), seen)
            self.assertLessEqual(int(seen[0].split("=")[1]), 60_000_000)
            self.assertIn("READY=1", seen)
            self.assertIn("WATCHDOG=1", seen)
            self.assertLess(seen.index(seen[0]), seen.index("READY=1"))

    def test_termination_ends_with_the_signal(self):
        import signal
        with fresh() as c:
            c.register()
            start = time.time()
            c.process.send_signal(signal.SIGTERM)
            self.assertEqual(c.process.wait(timeout=10), -signal.SIGTERM)
            self.assertLess(time.time() - start, 7)

    def test_zero_http_concurrency_still_probes(self):
        from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

        class Ok(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_GET(self):
                self.send_response(200)
                self.send_header("Content-Length", "2")
                self.end_headers()
                self.wfile.write(b"ok")
        target = ThreadingHTTPServer(("127.0.0.1", 0), Ok)
        self.addCleanup(target.server_close)
        self.addCleanup(target.shutdown)
        threading.Thread(target=target.serve_forever, daemon=True).start()
        c = self.enterContext(fresh(SYNTHETICS_HTTP_CONCURRENCY="0", SYNTHETICS_POLL_SECONDS="5"))
        c.register()
        check = c.call("POST", "synthetics/checks", dict(
            name="Local", checkType="http", intervalSeconds=3600, timeoutSeconds=3, failureThreshold=1,
            config=dict(url=f"http://127.0.0.1:{target.server_port}/")), scoped=True, status=201)
        path = f"synthetics/checks/{check['id']}"
        c.call("POST", path + "/run", {}, scoped=True)
        window = dict(fromDate=iso(AT), toDate=iso(time.time() + 60), pagination=dict(page=1, pageSize=10))
        for _ in range(100):
            runs = c.call("POST", path + "/results", window, scoped=True)
            if runs["data"]:
                break
            time.sleep(.1)
        self.assertEqual(runs["data"][0]["statusCode"], 200)


if __name__ == "__main__":
    unittest.main()
