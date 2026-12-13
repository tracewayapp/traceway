import unittest
from server import fresh, PAGE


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
        request(pages,data,status=422)
        url = pages+"/"+str(page["id"])
        self.assertEqual(request(pages)["statusPages"][0]["name"],"Test")
        c.call("GET","status/shop",token="",status=404)
        request(url,dict(data,isPublic=True),"PUT")
        request(url+"/logo",b"<svg/>",status=422)
        png = b"\x89PNG\r\n\x1a\n"+bytes(256)
        request(url+"/logo",png)
        self.assertEqual(c.call("GET","status/shop/logo",token=""),png)
        q = url+"/incidents"
        request(q,dict(title=""),status=422)
        incident = request(q,dict(title="Outage",message="Checking"),status=201)
        path = "incidents/"+str(incident["id"])
        updates = path+"/updates"
        request(path,dict(title="Shop offline"),"PUT")
        request(updates,dict(status="bad"),status=422)
        update = request(updates,dict(status="resolved",message="Fixed"),status=201)
        self.assertIsNotNone(request(updates)["incident"]["resolvedAt"])
        history = request(q)
        self.assertEqual(history["data"][0]["updatesCount"],2)
        self.assertEqual(request("incidents")["incidents"][0]["title"],"Shop offline")
        self.assertEqual(request("overview/incidents",PAGE)["pagination"]["total"],1)
        self.assertEqual(request("overview/counts")["downMonitorsCount"],0)
        self.assertEqual(request("overview/monitors")["checks"][0]["projectName"],"Orders")
        public = c.call("GET","status/shop",token="")
        self.assertTrue(public["hasLogo"])
        entry, = public["pastIncidents"]
        self.assertEqual(entry["updates"][0]["message"],"Fixed")
        for key in ["id","errorMessage","projectId","checkId"]:
            self.assertNotIn(key,entry)
        self.assertNotIn("createdBy",entry["updates"][0])
        request(updates+"/"+str(update["id"]),method="DELETE")
        request(path,method="DELETE")
        self.assertEqual(c.call("GET","status/shop",token="")["pastIncidents"],[])
        request(url,method="DELETE")
        c.call("GET","status/shop",token="",status=404)


if __name__ == "__main__":
    unittest.main()
