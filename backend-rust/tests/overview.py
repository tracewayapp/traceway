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
        def check(row, order):
            self.assertEqual(list(row), [k for k in order if k in row])
            self.assertLessEqual(set(row), set(order))
        check(health, ["chReachable","chUptimeSec","partsCount","partsByTable","activeMerges","longestMergeSec",
            "errorsRecent","memoryUsageBytes","memoryTotalBytes","telemetryBackend","droppedRows","droppedRowsTotal",
            "insertFailures","ingestRejected","spanPartitionTimeFallbacks","engine","outbox","synthetics","slo",
            "clientMetrics"])
        check(health["outbox"], ["pending","sending","oldestPendingAgeSec","failedRows","sentTotal",
                                  "terminalFailuresTotal"])
        check(health["synthetics"], ["browserMode","queuedRuns","claimedRuns","oldestQueuedAgeSec","checksDown",
                                      "runnersOnline","executedTotal","missedTotal"])
        check(health["slo"], ["computedTotal","errorsTotal","timeoutsTotal","lastTickAt","runningForSec",
                               "ownedShards","instances","lastTick","freshness"])
        self.assertEqual(list(health["slo"]["freshness"]), ["enabled","stale","maxStalenessSec","backfillPending"])
        metrics = health["clientMetrics"]
        self.assertEqual(list(metrics), ["requests","observations","cells","maxCells","foldedDimensions","flushes",
            "lastFlushMs","lastFlushRows","duplicatePayloads","dropped","droppedTotal"])
        self.assertEqual(list(metrics["dropped"]), sorted(metrics["dropped"]))
        self.assertEqual(list(health["droppedRows"]), sorted(health["droppedRows"]))


if __name__ == "__main__":
    unittest.main()
