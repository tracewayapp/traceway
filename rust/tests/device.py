"""The local test account approves or denies its own disposable device."""
from server import fresh
import statistics
import sys
import time
import unittest
from urllib.parse import urlencode


class Device(unittest.TestCase):
    def setUp(self):
        self.c = self.enterContext(fresh())
        self.c.register()

    def start(self, client="traceway-cli", status=200):
        return self.c.call("POST", "auth/device/authorize", dict(client_id=client),
                           status=status, token="")

    def poll(self, request, status=400):
        return self.c.call("POST", "auth/token", urlencode(dict(
            grant_type="urn:ietf:params:oauth:grant-type:device_code",
            device_code=request["device_code"])).encode(), status=status, token="",
            headers={"Content-Type":"application/x-www-form-urlencoded"})

    def test_denial(self):
        self.assertEqual(self.start("unknown", 400), {"error":"invalid_client"})
        request = self.start("")
        self.assertEqual((request["expires_in"], request["interval"]), (600, 5))
        code = request["user_code"]
        self.assertRegex(code, "^[0-9A-Z]{4}-[0-9A-Z]{4}$")
        self.assertTrue(request["verification_uri_complete"].endswith("/device?user_code=" + code))
        self.assertEqual(self.poll(request), {"error":"authorization_pending"})
        self.assertEqual(self.poll(request), {"error":"slow_down"})
        self.c.call("POST", "device/deny", dict(user_code=code.lower()))
        self.c.call("POST", "device/approve", dict(user_code=code), status=404)
        self.assertEqual(self.poll(request), {"error":"access_denied"})

    def test_approval(self):
        for client, scope in [("traceway-cli","read"), ("traceway-mcp","read"),
                              ("traceway-cli-write","write")]:
            request = self.start(client)
            code = request["user_code"]
            path = "device?user_code=" + code.lower()
            info = self.c.call("GET", path)
            self.assertEqual(info["scope"], "traceway:" + scope)
            self.assertEqual(info["status"], "pending")
            org, = info["grantee"]["organizations"]
            self.assertEqual((org["role"], org["projectCount"], org["agentWriteEnabled"]),
                             ("owner", 1, False))
            self.c.call("POST", "device/approve", dict(user_code=code))
            reply = self.poll(request, 200)
            self.assertEqual(reply["scope"], info["scope"])
            self.c.call("GET", "projects", token=reply["access_token"])
            self.c.call("GET", path, status=404)
            self.assertEqual(self.poll(request), {"error":"expired_token"})

    def bench(self):
        path = "device?user_code=" + self.start()["user_code"]
        samples = []
        for _ in range(110):
            start = time.perf_counter_ns()
            self.c.call("GET", path)
            samples.append((time.perf_counter_ns()-start)/1000)
        print(statistics.median(samples[10:]), sorted(samples[10:])[94])


if __name__ == "__main__":
    if "--bench" in sys.argv:
        Device("bench").debug()
    else:
        unittest.main()
