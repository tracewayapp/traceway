"""Cross each Go rate limit on a loopback server and check the response at the boundary."""
import json
import re
import unittest
from route_catalog import entries
from server import fresh


class Limits(unittest.TestCase):
    def setUp(self):
        self.c=self.enterContext(fresh())
        self.c.register()

    def request(self, method, path, body=b'{}', mime='application/json'):
        conn=self.c.conn
        conn.request(method,path,body,{"Authorization":"Bearer "+self.c.token,"Content-Type":mime})
        r=conn.getresponse()
        return r.status,r.getheader("Retry-After"),r.read()

    def rejected(self, result, seconds):
        status, hint, data = result
        self.assertEqual(status,429,data[:100])
        self.assertTrue(seconds-6 <= int(hint) <= seconds,hint)
        self.assertEqual(json.loads(data),{"error":f"Too many requests, try again in {hint}s"})

    def test_windows(self):
        for route,_,chain in entries():
            for guard in chain:
                if not guard.startswith("RateLimit"):
                    continue
                count, window = guard.split("(")[1].rstrip(")").split(", ")
                count = int({"embedOpensPerMinute":"60","embedWidgetReadsPerMinute":"600"}.get(count,count))
                n,_,unit = window.rpartition("*")
                seconds = int(n or 1)*{"time.Hour":3600,"time.Minute":60}[unit]
                method,path=route.split()
                with self.subTest(route=route):
                    for i in range(count+1):
                        if i==0 and path=="/api/register":
                            continue
                        # Vary route parameters to detect a limiter keyed by raw URL.
                        result=self.request(method,re.sub(r":\w+",str(i+1000),path))
                        if i==count:
                            self.rejected(result,seconds)
                        else:
                            self.assertNotEqual(result[0],429,i)

    def test_shared_oauth(self):
        for i in range(60):
            path = "/api/auth/token" if i%2 else "/api/auth/device/token"
            self.assertNotEqual(self.request("POST",path)[0],429)
        for path in ("/api/auth/token","/api/auth/device/token"):
            self.rejected(self.request("POST",path,b'{"grant_type":"refresh_token"}'),60)
            for data, mime in [(b'{"grant_type":"device_code"}',"application/json"),
                (b'grant_type=urn:ietf:params:oauth:grant-type:device_code',"application/x-www-form-urlencoded")]:
                status,_,body=self.request("POST",path,data,mime)
                self.assertEqual((status,json.loads(body)),(400,{"error":"slow_down"}))


if __name__=="__main__":
    unittest.main()
