from contextlib import closing
import sqlite3
import time
import unittest
from server import fresh, CLICKHOUSE, WINDOW, PAGE, AT, iso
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
        if health["chReachable"]:
            self.assertGreater(health["partsCount"],0)
            self.assertEqual(health["partsCount"],sum(t["parts"] for t in health["partsByTable"]))
            self.assertGreater(health["memoryUsageBytes"],0)
            self.assertGreater(health["memoryTotalBytes"],health["memoryUsageBytes"])
        def check(row, names):
            self.assertLessEqual(set(row), set(names))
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
        check(health["slo"]["freshness"], ["enabled","stale","maxStalenessSec","backfillPending"])
        metrics = health["clientMetrics"]
        check(metrics, ["requests","observations","cells","maxCells","foldedDimensions","flushes",
            "lastFlushMs","lastFlushRows","duplicatePayloads","dropped","droppedTotal"])

    def test_organization_fields(self):
        c = self.enterContext(fresh())
        org = c.register()["organizations"][0]["id"]
        root = f"organizations/{org}/"
        keys = lambda o: ",".join(sorted(o))
        fields = lambda names: ",".join(sorted(names.split(",")))
        data = frame()
        data["collectionFrames"][0]["metrics"].append(dict(name="cpu.used_pcnt",value=5,recordedAt=iso(AT)))
        c.call("POST","report",data,token=c.ingest)
        servers = c.call("GET",root+"overview/servers")
        self.assertEqual(keys(servers),fields("partial,refreshedAt,servers,hadServers"))
        self.assertEqual(keys(servers["servers"][0]),fields("serverName,projectId,projectName,cpuPct,memoryPct,diskPct,"
            "networkRxBps,networkTxBps,lastReportedAt,trend,telemetrySource,dashboardId,hostName,hostId,hostArch,"
            "osType,osDescription,cloudProvider,cloudRegion,k8sClusterName,k8sNodeName"))
        issues = c.call("POST",root+"overview/issues",dict(WINDOW,**PAGE))
        self.assertEqual(keys(issues),fields("data,pagination,partial"))
        self.assertEqual(keys(issues["data"][0]),
            fields("exceptionHash,stackTrace,lastSeen,firstSeen,count,hourlyTrend,projectId,projectName"))
        c.call("POST","synthetics/checks",dict(name="Shop",checkType="http",intervalSeconds=3600,timeoutSeconds=3,
            enabled=False,failureThreshold=2,config=dict(url="https://example.invalid")),status=201,scoped=True)
        check_keys = ("id,projectId,name,checkType,enabled,intervalSeconds,timeoutSeconds,config,failureThreshold,"
            "currentStatus,consecutiveFailures,lastRunAt,lastStateChangeAt,nextRunAt,createdAt,updatedAt")
        self.assertEqual(keys(c.call("GET",root+"overview/monitors")["checks"][0]),fields(check_keys+",projectName,aggregates"))
        self.assertEqual(keys(c.call("POST","synthetics/overview",{},scoped=True)["checks"][0]),fields(check_keys+",aggregates"))
        self.assertEqual(keys(c.call("POST",root+"overview/incidents",PAGE)),fields("data,pagination"))


def gauge(name, points):
    """Points of (time, value, tags)."""
    return dict(name=name, gauge=dict(dataPoints=[dict(timeUnixNano=str(t*10**9),asDouble=v,
        attributes=[dict(key=k,value=dict(stringValue=x)) for k,x in tags.items()]) for t,v,tags in points]))


class Organization(unittest.TestCase):
    def setUp(self):
        self.c = self.enterContext(fresh(HEALTH_DEEP_TOKEN="test-operator-key"))
        self.root = f'organizations/{self.c.register()["organizations"][0]["id"]}/overview/'

    def test_servers(self):
        """Servers come most recent report first, and a rate adds up those of each network device."""
        now = int(time.time())//60*60
        times = [now-60*i-7 for i in (4,3,2)]
        idle = lambda t: gauge("system.cpu.utilization",[(t,.75,dict(state="idle")),(t,.2,dict(state="user"))])
        # The second device counts from far above the first and was replaced once: its counter fell.
        network = gauge("system.network.io",
            [(t,6000.*i,dict(direction="receive",device="eth0")) for i,t in enumerate(times)] +
            [(t+1,9e9+600*i,dict(direction="receive",device="eth1")) for i,t in enumerate(times)] +
            [(t,v,dict(direction="transmit",device="eth0")) for t,v in zip(times,(9000.,9600.,0.))] +
            [(t+1,1200.*i,dict(direction="transmit",device="eth1")) for i,t in enumerate(times)])
        disks = gauge("system.filesystem.utilization",[(times[2],1.,dict(mode="ro")),(times[2],.4,dict(mode="rw"))])
        hosts = [("quiet",[idle(times[0])]),("busy",[idle(times[2]),network,disks]),
                 ("memory only",[gauge("system.memory.utilization",[(times[2],.5,dict(state="used"))])]),
                 ("agent",[gauge("cpu.used_pcnt",[(times[1],150.,{})])])]
        self.c.call("POST","otel/v1/metrics",dict(resourceMetrics=[dict(scopeMetrics=[dict(metrics=metrics)],
            resource=dict(attributes=[dict(key="service.name",value=dict(stringValue=name))])) for name,metrics in hosts]),
            token=self.c.ingest)
        servers = self.c.call("GET",self.root+"servers")["servers"]
        self.assertEqual([s["serverName"] for s in servers],["busy","agent","quiet"])
        busy, agent, _ = servers
        self.assertEqual([busy[k] for k in ("cpuPct","diskPct","networkRxBps","networkTxBps")],[25,40,110,20])
        self.assertEqual((agent["cpuPct"],agent["telemetrySource"]),(100,"sdk"))

    def test_servers_are_remembered(self):
        """The page keeps its list of servers for a week after the last report."""
        now, day = int(time.time()), 86400
        read = lambda: (lambda answer: (len(answer["servers"]),answer["hadServers"]))(self.c.call("GET",self.root+"servers"))
        self.assertEqual(read(),(0,False))
        for name, ago, expected in (("queue.depth",60,(0,False)),("cpu.used_pcnt",8*day,(0,False)),
                                    ("cpu.used_pcnt",6*day,(0,True)),("cpu.used_pcnt",60,(1,True))):
            self.c.call("POST","otel/v1/metrics",dict(resourceMetrics=[dict(
                scopeMetrics=[dict(metrics=[gauge(name,[(now-ago,40.,{})])])],
                resource=dict(attributes=[dict(key="service.name",value=dict(stringValue="web"))]))]),token=self.c.ingest)
            self.assertEqual(read(),expected,(name,ago))

    def test_issues(self):
        """Without an order, or with one the list does not know, the issue seen last comes first."""
        def stacks(name,*times):
            return [dict(stackTrace=f"{name}: failed",recordedAt=iso(t),attributes={}) for t in times]
        self.c.call("POST","report",dict(collectionFrames=[dict(stackTraces=stacks("Old",AT,AT+1,AT+2)+
            stacks("Whole",AT+20)+stacks("Half",AT+20.5))]),token=self.c.ingest)
        def names(**options):
            rows = self.c.call("POST",self.root+"issues",dict(WINDOW,**{**PAGE,**options}))["data"]
            return [r["stackTrace"].split(":")[0] for r in rows]
        latest = ["Half","Whole","Old"]
        self.assertEqual([names(),names(orderBy="impact"),names(orderBy="last_seen")],[latest]*3)
        self.assertEqual(names(orderBy="last_seen_asc"),latest[::-1])
        self.assertEqual(names(orderBy="count")[0],"Old")

    @unittest.skipIf(CLICKHOUSE, "opens the main database file")
    def test_health_without_a_section(self):
        with closing(sqlite3.connect(self.c.directory/"traceway.db")) as db:
            db.execute("ALTER TABLE synthetic_runners RENAME TO gone")
        health = self.c.call("GET","health/deep",token="test-operator-key")
        self.assertNotIn("synthetics",health)
        self.assertEqual((health["outbox"]["pending"],health["slo"]["freshness"]["enabled"]),(0,0))

    @unittest.skipIf(CLICKHOUSE, "opens the main database file")
    def test_failure_is_logged(self):
        """The cause of a 500 is in the log. Rust prints the route instead of a path that holds a token."""
        with closing(sqlite3.connect(self.c.directory/"traceway.db")) as db:
            db.execute("ALTER TABLE invitations RENAME TO gone")
        self.c.call("GET","invitations/secret-token",status=500)
        self.c.output.seek(0)
        text = self.c.output.read().decode()
        self.assertIn("no such table: invitations",text)
        if "[GIN" not in text:
            self.assertRegex(text,r"ERROR: GET /api/invitations/:token answered 500 after \d+ ms: .*no such table")
            self.assertNotIn("secret-token",text)


if __name__ == "__main__":
    unittest.main()
