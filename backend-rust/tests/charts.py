import unittest
from server import fresh, WINDOW, logs
from traces import batch


class Charts(unittest.TestCase):
    def test_numeric(self):
        c = self.enterContext(fresh())
        c.register()
        def chart(path, **filters):
            return c.call("POST", path, dict(WINDOW, **filters), scoped=True)
        for _ in range(2):
            c.call("POST","otel/v1/traces",batch(),token=c.ingest)
        dist = chart("spans/distribution",bins=5)
        self.assertAlmostEqual(dist["p95"],71)
        self.assertEqual([x["count"] for x in dist["bins"]],[2,1,0,0,1])
        self.assertEqual(chart("spans/series",name="SELECT")["buckets"][0]["sum"],20)
        attr = chart("spans/series",attribute="db.statement")
        self.assertEqual((attr["present"],attr["numeric"],attr["buckets"]),(1,0,[]))
        data = logs(9)
        for i,s in enumerate(["01","-5","1e999","0.25","2e1"," 2","null","1.1.1"]):
            data["resourceLogs"][0]["scopeLogs"][0]["logRecords"][i]["attributes"][1]["value"] = dict(stringValue=s)
        c.call("POST","otel/v1/logs",data,token=c.ingest)
        target = dict(scope="log",key="ms")
        dist = chart("logs/attribute-distribution",attribute=target)
        self.assertEqual((dist["present"],dist["numeric"],dist["p50"]),(9,4,4.125))
        self.assertFalse(dist["integral"])
        self.assertEqual(sum(b["count"] for b in dist["bins"]),4)
        counts = chart("logs/attribute-series",attribute=target,minSeverity=17)
        self.assertEqual(counts["numeric"],2)
        self.assertEqual(sum(b["sum"] for b in counts["buckets"]),28)
        c.call("POST","logs/attribute-series",WINDOW,scoped=True,status=422)


if __name__ == "__main__":
    unittest.main()
