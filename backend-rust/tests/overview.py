import unittest
from server import fresh, WINDOW, PAGE, AT, iso
from native import frame


class Overview(unittest.TestCase):
    def test_metrics(self):
        c = self.enterContext(fresh(HEALTH_DEEP_TOKEN="test-operator-key"))
        org = c.register()["organizations"][0]["id"]
        root = f"organizations/{org}/overview/"
        def get(path):
            return c.call("GET",path,scoped=True)
        self.assertFalse(get("dashboard/overview")["hasData"])
        data = frame()
        for name,value in [("cpu.used_pcnt",85),("go.go_routines",99),("mem.total",10485760),("mem.used",2097152)]:
            data["collectionFrames"][0]["metrics"].append(dict(name=name,value=value,recordedAt=iso(AT)))
        c.call("POST","report",data,token=c.ingest)
        overview = get("dashboard/overview")
        self.assertTrue(overview["hasData"])
        self.assertEqual(overview["recentIssues"][0]["stackTrace"],"Error: failed")
        self.assertEqual(overview["worstEndpoints"][0]["endpoint"],"GET /orders")
        self.assertEqual(len(get("dashboard")["metrics"]),11)
        self.assertEqual(get("metrics/server")["metrics"][0]["status"],"warning")
        self.assertEqual(get("metrics/application")["metrics"][0]["value"],99)
        self.assertEqual([x["value"] for x in get("metrics/stats")["metrics"]],[2,1,25,50])
        self.assertEqual(c.call("POST","stats",{},scoped=True)["cpuUsage"]["current"],85)
        server, = get(root+"servers")["servers"]
        self.assertEqual((server["serverName"],server["cpuPct"],server["memoryPct"]),("api",85,20))
        issues = c.call("POST",root+"issues",dict(WINDOW,**PAGE))
        self.assertEqual(issues["data"][0]["projectId"],c.project)
        c.call("GET","health/deep",status=401)
        health = c.call("GET","health/deep",token="test-operator-key")
        self.assertEqual(health["droppedRowsTotal"],0)
        self.assertEqual(health["chReachable"],health["telemetryBackend"]=="clickhouse")
        self.assertEqual(health["ingestRejected"],0)

    def test_organization_key_order(self):
        c = self.enterContext(fresh())
        org = c.register()["organizations"][0]["id"]
        root = f"organizations/{org}/"
        keys = lambda o: ",".join(o)
        data = frame()
        data["collectionFrames"][0]["metrics"].append(dict(name="cpu.used_pcnt",value=5,recordedAt=iso(AT)))
        c.call("POST","report",data,token=c.ingest)
        servers = c.call("GET",root+"overview/servers")
        self.assertEqual(keys(servers),"partial,refreshedAt,servers")
        self.assertEqual(keys(servers["servers"][0]),"serverName,projectId,projectName,cpuPct,memoryPct,diskPct,"
            "networkRxBps,networkTxBps,lastReportedAt,trend,telemetrySource,dashboardId,hostName,hostId,hostArch,"
            "osType,osDescription,cloudProvider,cloudRegion,k8sClusterName,k8sNodeName")
        issues = c.call("POST",root+"overview/issues",dict(WINDOW,**PAGE))
        self.assertEqual(keys(issues),"data,pagination,partial")
        self.assertEqual(keys(issues["data"][0]),"exceptionHash,stackTrace,lastSeen,firstSeen,count,hourlyTrend,projectId,projectName")
        c.call("POST","synthetics/checks",dict(name="Shop",checkType="http",intervalSeconds=3600,timeoutSeconds=3,
            enabled=False,failureThreshold=2,config=dict(url="https://example.invalid")),status=201,scoped=True)
        check_keys = ("id,projectId,name,checkType,enabled,intervalSeconds,timeoutSeconds,config,failureThreshold,"
            "currentStatus,consecutiveFailures,lastRunAt,lastStateChangeAt,nextRunAt,createdAt,updatedAt")
        self.assertEqual(keys(c.call("GET",root+"overview/monitors")["checks"][0]),check_keys+",projectName,aggregates")
        self.assertEqual(keys(c.call("POST","synthetics/overview",{},scoped=True)["checks"][0]),check_keys+",aggregates")
        self.assertEqual(keys(c.call("POST",root+"overview/incidents",PAGE)),"data,pagination")


if __name__ == "__main__":
    unittest.main()
