import time
import unittest
from native import frame
from server import fresh, WINDOW


class Objectives(unittest.TestCase):
    def test_slos(self):
        c = self.enterContext(fresh())
        c.register()
        c.call("POST", "report", frame(), token=c.ingest)
        def request(m, path="", body=None, status=200):
            return c.call(m, "slos"+path, body, scoped=True, status=status)
        for kind, cfg, good, total in [
            ("endpoint",dict(good="availability"),1,2),
            ("endpoint",dict(good="latency", latencyThresholdMs=49),1,2),
            ("span",dict(good="latency",latencyThresholdMs=50),5,5),
            ("span",dict(good="availability",name="db"),1,1),
            ("task",{},1,1), ("session",{},0,1),
            ("monitor",dict(checkIds=[1]),0,0),
            ("metric",dict(metricName="orders",aggregation="avg",operator="lt",threshold=42),0,1)
        ]:
            with self.subTest(kind=kind, config=cfg):
                result = request("POST","/preview",dict(sliKind=kind,sliConfig=cfg,bucketMinutes=5))
                self.assertEqual((result["good"],result["total"]),(good,total))
                self.assertEqual(result["sli"],100*good/total if total else None)
        data = dict(name=" API ",windowDays=7,sliKind="endpoint",sliConfig=dict(good="availability"),targetPercent=95)
        for update in [dict(name=""),dict(windowDays=99),dict(targetPercent=100),
                       dict(sliKind="monitor",sliConfig=dict(checkIds=[99])),
                       dict(sliConfig=dict(good="latency"))]:
            request("POST","",dict(data,**update),422)
        obj = request("POST","",data,201)
        self.assertEqual(obj["name"],"API")
        self.assertEqual(obj["status"],"no_data")
        path = "/"+str(obj["id"])
        for _ in range(100):
            row = request("GET",path)
            if row["slo"]["status"]=="breached":
                break
            time.sleep(.1)
        self.assertEqual(row["rules"],[])
        self.assertAlmostEqual(row["slo"]["budgetRemaining"],-900)
        self.assertAlmostEqual(row["slo"]["burnRate6h"],10)
        self.assertEqual(request("GET","/breached-count"),{"count":1})
        bucket, = request("POST",path+"/series",dict(WINDOW,intervalMinutes=1))["buckets"]
        self.assertEqual((bucket["good"],bucket["total"]),(1,2))
        updated = request("PUT",path,dict(data,targetPercent=80))
        self.assertEqual(updated["revision"],1)
        self.assertEqual(updated["currentSli"],50)
        updated = request("PUT",path,dict(data,sliKind="task",sliConfig={},enabled=False))
        self.assertIsNone(updated["currentSli"])
        self.assertEqual(request("GET")["slos"][0]["enabled"],False)
        self.assertEqual(request("DELETE",path),{"deleted":True})
        request("GET",path,status=404)
        self.assertEqual(request("GET")["slos"],[])


if __name__ == "__main__":
    unittest.main()
