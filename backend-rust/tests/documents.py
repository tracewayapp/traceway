import unittest
from server import fresh


class Documents(unittest.TestCase):
    def setUp(self):
        self.c = self.enterContext(fresh())
        self.org = self.c.register()["organizations"][0]["id"]

    def call(self, method, path, body=None, status=200, **kwargs):
        return self.c.call(method, path, body, status=status, scoped=True, **kwargs)

    def test_revision(self):
        f = self.call
        p = "post-mortems"
        f("POST", p, dict(title=" "), 422)
        f("POST", p, dict(title="Test", tags=["1"*51]), 422)
        x = f("POST", p, dict(title="  Outage ", tags=["DB", " db", " East ", ""]), 201)
        self.assertEqual(x["tags"], ["db", "east"])
        path = f"{p}/{x['id']}"
        self.assertEqual(f("GET", path)["createdByName"], "Owner")
        keys = ["id","organizationId","projectId","incidentId","title","contentMd","tags","createdBy","updatedBy","createdAt","updatedAt"]
        self.assertEqual(list(x), keys)
        self.assertEqual(list(f("GET", path)), keys+["createdByName","updatedByName"])
        self.assertEqual(list(f("GET", p)["data"][0]), [k for k in keys if k!="contentMd"]+["createdByName","updatedByName"])
        body = dict(title="Outage", tags=x["tags"], expectedUpdatedAt=x["updatedAt"])
        self.assertEqual(f("PUT", path, body)["updatedAt"], x["updatedAt"])
        f("PUT", path, dict(body, contentMd="Disk full", tags=["East"]))
        f("PUT", path, dict(body, title="Stale"), 409)
        events = f("GET", path+"/activity")["events"]
        self.assertEqual([e["changes"] for e in events], [["content","tags"], []])
        self.assertEqual(f("GET", p+"?search=disk&tag=east")["pagination"]["total"], 1)
        self.assertEqual(f("GET", p+"?tag=db&tag=east")["data"], [])
        other = f("POST", "projects", dict(name="Other", framework="gin"), 201)
        self.c.call("GET", path+"?projectId="+other["id"], status=404)
        self.assertTrue(f("DELETE", path)["deleted"])
        f("GET", path, status=404)

    def test_search(self):
        from urllib.parse import urlencode
        ids = {}
        for title, content, tags in [("100% Disk", "first_line", ["db_main", "50%"]), ("1000 disks", "firstXline", ["dbxmain", "500"]),
                                     (r"C:\temp", "Checkout DOWN", ["db"]), ("Plain", 'say "db"', [])]:
            ids[self.call("POST", "post-mortems", dict(title=title, contentMd=content, tags=tags), 201)["id"]] = title
        titles = list(ids.values())
        for query, found in [
            (dict(), [3, 2, 1, 0]), (dict(search=" DISK "), [1, 0]), (dict(search="0%"), [0]), (dict(search="t_l"), [0]),
            (dict(search=":\\"), [2]), (dict(search="checkout down"), [2]), (dict(search="dbxmain"), [1]),
            (dict(search="'"), []), (dict(tag="db"), [2]), (dict(tag="DB_MAIN"), [0]), (dict(tag="50%"), [0]),
            (dict(tag=["db_main", "50%"]), [0]), (dict(tag=["db_main", "500"]), []), (dict(tag=["", " "]), [3, 2, 1, 0]),
            (dict(search="disk", tag="500"), [1])]:
            with self.subTest(query=query):
                answer = self.call("GET", "post-mortems?" + urlencode(query, doseq=True))
                self.assertEqual([ids[row["id"]] for row in answer["data"]], [titles[i] for i in found])
                self.assertEqual(answer["pagination"]["total"], len(found))
        for page, size, found in [(1, 3, [3, 2, 1]), (2, 3, [0]), (3, 3, [])]:
            answer = self.call("GET", f"post-mortems?page={page}&pageSize={size}")
            self.assertEqual([ids[row["id"]] for row in answer["data"]], [titles[i] for i in found])
            self.assertEqual(answer["pagination"], dict(page=page, pageSize=size, total=4, totalPages=2))

    def test_embed(self):
        f = self.call
        b = f("POST", "dashboards", dict(name="Public"), 201)
        p = f"dashboards/{b['id']}"
        widget = dict(title="Total", widgetType="line_chart",
                      config=dict(sources=[dict(type="promql", query="vector(42)", label="Example",
                                                tagFilters={"tenant":"private"})]))
        w = f("POST", p+"/widgets", widget, 201)
        issue = p+"/embed-token"
        f("POST", issue, {"extra":True}, 400)
        for opts in (dict(expiresInDays=91),dict(tagFilters={"a":""}),dict(tagFilters={"__name__":"x"})):
            f("POST", issue, opts, 422)
        f("POST", issue+"?timeframe=1m&timeframe=2m", {}, 422)
        link = f("POST", issue+"?timeframe=30m&theme=dark", dict(expiresInDays=1), 201)
        path = "embedded-dashboards/"+link["dashboardUuid"]
        self.assertIn("&theme=dark#token=", link["embedPath"])
        f("GET", "projects", token=link["token"],status=401)
        f("GET", path, status=401)
        view = f("GET", path, token=link["token"])
        self.assertEqual(view["widgets"][0]["config"]["sources"], [dict(type="promql",label="Example")])
        r = f("GET", path+"/widgets/"+w["id"], token=view["widgetToken"])["results"][0]
        self.assertEqual(r["name"],"PromQL")
        self.assertEqual(r["series"]["__all__"][0]["value"],42)
        f("DELETE", p+"/apply/"+self.c.project)
        f("GET", path, status=404, token=link["token"])

    def test_widgets(self):
        f = self.call
        d = "dashboards"
        original, = f("GET", d)["dashboards"]
        self.assertEqual(original["templateKey"], "traceway-otel-agent")
        opts = dict(name="Latency", description="HTTP")
        item = f("POST", d, opts, 201)
        f("POST", d, opts, 422)
        p = f"{d}/{item['id']}"
        self.assertEqual(f("GET", p)["appliedProjectIds"], [self.c.project])
        f("PUT", p, dict(description="Changed"))
        w = p+"/widgets"
        widget = dict(title="Chart", widgetType="line_chart", config=dict(sources=[dict(name="time")]))
        f("POST", w, dict(widget, config={}), 422)
        a = f("POST", w, widget, 201)["id"]
        b = f("POST", w, dict(widget, title="Second"), 201)["id"]
        f("PUT", w+"/"+b, dict(widget, title="New"))
        f("PUT", w+"/reorder", dict(widgetIds=[b,b]), 422)
        f("PUT", w+"/reorder", dict(widgetIds=[b,a]))
        star = w+"/"+b+"/star"
        self.assertTrue(f("PUT", star, {})["isStarred"])
        detail = f("GET", p)
        self.assertEqual([x["title"] for x in detail["widgets"]], ["New","Chart"])
        self.assertTrue(detail["widgets"][0]["isStarred"])
        starred, = f("GET", d+"/starred")
        sid = starred["id"]
        f("PUT", f"starred-widgets/{sid}", dict(colSpan=2, size="lg"))
        stale=f("PUT","starred-widgets/reorder",dict(ids=[sid,sid]),422)
        self.assertEqual(stale["error"],"The widget list is out of date. Please refresh and try again.")
        f("PUT", "starred-widgets/reorder", dict(ids=[sid]))
        self.assertEqual(f("GET", d+"/starred")[0]["homeColSpan"], 2)
        f("DELETE", w+"/"+b)
        self.assertEqual(f("GET", d+"/starred"), [])
        copy = f("POST", p+"/copy", dict(name="Copy",applyToProjectIds=[self.c.project]), 201)
        ids = [copy["id"], item["id"], original["id"]]
        stale=f("PUT",d+"/reorder",dict(dashboardIds=ids+ids),422)
        self.assertEqual(stale["error"],"The dashboard list is out of date. Please refresh and try again.")
        f("PUT", d+"/reorder", dict(dashboardIds=ids))
        self.assertEqual([x["id"] for x in f("GET", d)["dashboards"]], ids)
        f("DELETE", p+"/apply/"+self.c.project)
        self.assertEqual(f("GET", p)["appliedProjectIds"], [])
        f("PUT", p+"/apply", dict(projectIds=[self.c.project]))
        f("DELETE", p)
        f("GET", p, status=404)

    def test_project_hint(self):
        f = self.c.call
        d = self.call("POST", "dashboards", dict(name="Hint"), 201)
        for hint in ("00000000-0000-4000-8000-000000000001", "zz"):
            q = "?projectId=" + hint
            for path in ("dashboards/library", "dashboard-templates", f"dashboards/{d['id']}", f"dashboards/{d['id']}/export"):
                with self.subTest(path=path, hint=hint):
                    f("GET", path + q)
            f("PUT", f"dashboards/{d['id']}{q}", dict(name="Hint"))
            f("GET", "dashboards" + q, status=400 if hint == "zz" else 403)

    def test_templates(self):
        f = self.call
        d = "dashboards"
        orig, = f("GET", d)["dashboards"]
        f("DELETE", d+"/"+str(orig["id"]))
        self.assertTrue(f("GET", d)["canPopulateDefaults"])
        f("POST", d+"/populate-defaults", {}, 201)
        f("POST", d+"/populate-defaults", {}, 422)
        templates = f("GET", "dashboard-templates?search=golang")["templates"]
        self.assertIn("golang", [t["key"] for t in templates])
        installed = f("POST", "dashboard-templates/golang/install", dict(projectIds=[self.c.project]), 201)
        path = f"{d}/{installed['id']}/export"
        doc = f("GET", path)
        self.assertTrue(doc["widgets"])
        self.assertEqual(doc["schemaVersion"], 1)
        self.assertNotIn("isStarred", doc["widgets"][0])
        self.assertEqual(len(f("GET", d+"/library")["organizations"][0]["dashboards"]), 2)
        bundle = f("GET", d+"/export?organizationId="+str(self.org))
        self.assertIn(doc, bundle["dashboards"])
        imported = f("POST", d+"/import", dict(data=doc,mode="upsert"), 201)
        self.assertEqual((imported["created"], imported["updated"]), (0,1))
        doc["name"] = "New"
        good = dict(data=doc,mode="create")
        f("POST", d+"/import", dict(data=dict(dashboards=[doc,dict(doc,name="")])), 422)
        self.assertEqual(f("POST", d+"/import", good, 201)["created"], 1)

    def test_names(self):
        """Two dashboards of an organization cannot differ by case alone, in any alphabet."""
        f = self.call
        first = f("POST", "dashboards", dict(name="Équipe"), 201)
        f("POST", "dashboards", dict(name="équipe"), 422)
        other = f("POST", "dashboards", dict(name="Équipes"), 201)
        f("PUT", f"dashboards/{other['id']}", dict(name="ÉQUIPE"), 422)
        doc = dict(schemaVersion=1, name="éQUIPE", description="new", widgets=[])
        result = f("POST", "dashboards/import", dict(data=doc, mode="upsert"), 201)
        self.assertEqual((result["created"], result["updated"], result["dashboards"][0]["id"]), (0, 1, first["id"]))
        self.assertEqual((result["dashboards"][0]["name"], result["dashboards"][0]["description"]), ("Équipe", "new"))
        result = f("POST", "dashboards/import", dict(data=doc, mode="create"), 201)
        self.assertEqual(result["dashboards"][0]["name"], "éQUIPE (imported)")
        self.assertEqual(f("PUT", f"dashboards/{first['id']}", dict(name="ÉQUIPE"))["name"], "ÉQUIPE")


if __name__ == "__main__":
    unittest.main()
