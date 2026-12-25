"""Access tokens created only on the local, disposable test server."""
from server import fresh
import json
import socket
import statistics
import sys
import time
import unittest

PATH = "personal-access-tokens"


class Tokens(unittest.TestCase):
    def setUp(self):
        self.c = self.enterContext(fresh())
        self.org = self.c.register()["organizations"][0]["id"]

    def create(self, status=201, **kwargs):
        return self.c.call("POST", PATH, {"name":" reader ", **kwargs}, status=status)

    def test_validation(self):
        self.assertEqual(self.c.call("GET", PATH), [])
        for kw in [dict(name="  "), dict(name="界"*101), dict(scope="admin"),
                   dict(expiresInDays=0), dict(expiresInDays=3651), dict(scope="write"),
                   dict(scope="write", expiresInDays=91)]:
            self.create(422, **kw)
        item = self.create(name="界"*100, expiresInDays=3650, scope="traceway:read")
        self.assertIsNotNone(item["expiresAt"])
        self.assertEqual(item["scope"], "traceway:read")

    def test_lifecycle(self):
        item = self.create()
        self.assertEqual(item["name"], "reader")
        self.assertIsNone(item["expiresAt"])
        token = item["token"]
        self.assertTrue(token.startswith("twp_") and len(token) == 47)
        self.assertTrue(item["prefix"] == token[:12])
        self.c.call("GET", "projects", token=token)
        row, = self.c.call("GET", PATH, token=token)
        self.assertEqual(set(row), {"prefix", "name", "id", "createdAt", "lastUsedAt", "expiresAt", "scope"})
        url = PATH + "/" + row["id"]
        self.c.call("DELETE", url, token=token, status=403)
        self.c.call("POST", PATH, {"name":"another"}, token=token, scoped=True, status=403)
        self.assertEqual(self.c.call("DELETE", url), {"status":"revoked"})
        self.c.call("DELETE", url, status=404)
        self.c.call("GET", "projects", token=token, status=401)
        self.assertEqual(self.c.call("GET", PATH), [])

    def test_write_scope(self):
        write = self.create(scope="write", expiresInDays=90)["token"]
        self.assertTrue(write.startswith("tww_"))
        def create(status, scope):
            return self.c.call("POST", PATH, dict(scope=scope,name="child",expiresInDays=1),
                               token=write, scoped=True, status=status)
        create(403, "read")
        self.c.call("PUT", f"organizations/{self.org}/agent-access", dict(agentWriteEnabled=True))
        create(403, "write")
        self.assertEqual(create(201, "read")["scope"], "traceway:read")

    def test_a_change_is_recorded_when_the_client_hangs_up(self):
        self.c.call("PUT", f"organizations/{self.org}/agent-access", dict(agentWriteEnabled=True))
        token = self.create(scope="write", expiresInDays=1)["token"]
        for i in range(120):
            body = json.dumps(dict(title=f"outage {i}")).encode()
            head = (f"POST /api/post-mortems?projectId={self.c.project} HTTP/1.1\r\nHost: x\r\nAuthorization: Bearer {token}\r\n"
                    f"Content-Type: application/json\r\nContent-Length: {len(body)}\r\n\r\n")
            with socket.create_connection(("127.0.0.1", self.c.conn.port)) as client:
                client.sendall(head.encode() + body)
                time.sleep(.0003 + i % 20 * .0001)
        time.sleep(1)
        made = self.c.call("GET", "post-mortems", scoped=True)["pagination"]["total"]
        recorded = self.c.call("GET", f"organizations/{self.org}/agent-activity")["pagination"]["total"]
        self.assertGreater(made, 0)
        self.assertEqual(recorded, made)

    def bench(self):
        token = self.create()["token"]
        samples = []
        for _ in range(110):
            start = time.perf_counter_ns()
            self.c.call("GET", "projects", token=token)
            samples.append((time.perf_counter_ns()-start)/1000)
        print(statistics.median(samples[10:]), sorted(samples[10:])[94])


if __name__ == "__main__":
    if "--bench" in sys.argv:
        Tokens("bench").debug()
    else:
        unittest.main()
