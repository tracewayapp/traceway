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

    def test_register(self):
        def refused(description,body):
            self.assertEqual(self.c.call("POST","oauth/register",body,token="",status=400),
                             dict(error="invalid_client_metadata",error_description=description))
        refused("body must be a JSON object with client_name and redirect_uris",b"[]")
        refused("client_name is required and must be at most 100 characters",dict(client_name=" ",redirect_uris=["https://a/cb"]))
        refused("redirect_uris must contain between 1 and 10 entries",dict(client_name="x",redirect_uris=None))
        refused('redirect_uri "https://a:1:2/cb" is not a valid URL',dict(client_name="x",redirect_uris=["https://a:1:2/cb"]))
        refused('redirect_uri "https:///cb" must have a host',dict(client_name="x",redirect_uris=["https:///cb"]))
        refused('redirect_uri "DATA:x": scheme "data" is not allowed',dict(client_name="x",redirect_uris=["DATA:x"]))
        refused('redirect_uri "x/a:b" must be absolute',dict(client_name="x",redirect_uris=["x/a:b"]))
        refused('redirect_uri "https://a/cb#x" must not contain a fragment',dict(client_name="x",redirect_uris=["https://a/cb#x"]))
        refused('redirect_uri "https://u:p@a/cb" must not contain a user name',dict(client_name="x",redirect_uris=["https://u:p@a/cb"]))
        made=self.c.call("POST","oauth/register",dict(client_name="x",redirect_uris=["https://a/cb?b","myapp:/cb"]),token="",status=201)
        self.assertEqual(made["redirect_uris"],["https://a/cb?b","myapp:/cb"])

    def test_pkce(self):
        import base64
        import hashlib
        import json
        from urllib.parse import parse_qs,urlsplit
        c=self.c
        c.conn.request("GET","/.well-known/oauth-authorization-server")
        metadata=json.loads(c.conn.getresponse().read())
        self.assertEqual(metadata["code_challenge_methods_supported"],["S256"])
        bad=c.call("POST","oauth/register",dict(client_name="Local",redirect_uris=["http://example.invalid/cb"]),token="",status=400)
        self.assertEqual(bad["error"],"invalid_client_metadata")
        client=c.call("POST","oauth/register",dict(client_name=" Local ",redirect_uris=["http://localhost/cb"]),token="",status=201)
        cid=client["client_id"]
        self.assertEqual(c.call("GET","oauth/client?client_id="+cid)["grantee"]["organizations"][0]["role"],"owner")
        verifier="x"*60
        challenge=base64.urlsafe_b64encode(hashlib.sha256(verifier.encode()).digest()).decode().rstrip("=")
        uri="http://localhost:41312/cb"
        req=dict(client_id=cid,redirect_uri=uri,code_challenge=challenge,code_challenge_method="S256",state="a b&c",scope="traceway:write")
        self.assertEqual(c.call("POST","oauth/approve",dict(req,resource="https://invalid.example"),status=400)["error"],"invalid_target")
        self.assertEqual(c.call("POST","oauth/approve",dict(req,redirect_uri=uri+"2"),status=400)["error"],"invalid_redirect_uri")
        def decision(action):
            target=c.call("POST","oauth/"+action,req)["redirectTo"]
            args=parse_qs(urlsplit(target).query)
            self.assertEqual(args["state"],[req["state"]])
            return args
        self.assertEqual(decision("deny")["error"],["access_denied"])
        def redeem(code,proof=verifier,status=400):
            return c.call("POST","auth/token",dict(grant_type="authorization_code",code=code,code_verifier=proof,client_id=cid,redirect_uri=uri),status=status,token="")
        first=decision("approve")["code"][0]
        self.assertEqual(redeem(first,"z"*60)["error"],"invalid_grant")
        self.assertEqual(redeem(first)["error"],"invalid_grant")
        fresh=decision("approve")["code"][0]
        tokens=redeem(fresh,status=200)
        self.assertEqual(tokens["scope"],"traceway:write")
        self.assertEqual(list(tokens),["access_token","refresh_token","token_type","expires_in","email","scope"])
        self.assertEqual(redeem(fresh)["error"],"invalid_grant")
        self.assertEqual(c.call("GET","projects",token=tokens["access_token"])[0]["id"],c.project)
        refresh=c.call("POST","auth/device/token",dict(grant_type="refresh_token",refresh_token=tokens["refresh_token"]),token="")
        self.assertEqual(refresh["scope"],tokens["scope"])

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
            self.assertEqual(list(reply), ["access_token", "refresh_token", "token_type", "expires_in", "email", "scope"])
            self.assertEqual(list(info), ["user_code", "status", "clientName", "scope", "requestedAt", "expiresAt",
                                          "grantee"])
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
