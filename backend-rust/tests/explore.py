"""The logs, traces and service map of an organization, and the service map of one trace."""
import unittest

from server import AT, WINDOW, fresh, iso

SHOP, HEALTH, SECRET = "ab"*16, "ef"*16, "cd"*16


def attributes(**values):
    return [dict(key=key.replace("__","."),value=dict(stringValue=value)) for key, value in values.items()]


def resource(service):
    return dict(attributes=attributes(service__name=service))


def spans(service, *items):
    """Items of (trace, id, parent, kind, name, milliseconds, attributes)."""
    return dict(resourceSpans=[dict(resource=resource(service),scopeSpans=[dict(spans=[
        dict(traceId=trace,spanId=f"{i:016x}",parentSpanId=f"{parent:016x}" if parent else "",kind=kind,name=name,
             startTimeUnixNano=str(AT*10**9),endTimeUnixNano=str(AT*10**9+ms*10**6),attributes=attributes(**extra))
        for trace,i,parent,kind,name,ms,extra in items])])])


def records(service, *items):
    return dict(resourceLogs=[dict(resource=resource(service),scopeLogs=[dict(logRecords=[
        dict(timeUnixNano=str((AT+i)*10**9),severityNumber=severity,body=dict(stringValue=body))
        for i,(severity,body) in enumerate(items)])])])


class Explore(unittest.TestCase):
    def setUp(self):
        self.c = c = self.enterContext(fresh(CLOUD_MODE="true"))
        # Someone of another organization, whose telemetry must never show.
        foreign = c.register(email="outsider@example.com",organizationName="Elsewhere")
        self.outsider, self.foreign = c.token, c.project
        self.send("traces",spans("secret",(SECRET,5,0,2,"GET /secret",1,{})),foreign["project"]["token"])
        self.send("logs",records("secret",(17,"secret payment")),foreign["project"]["token"])
        own = c.register()
        self.organization, self.web = own["organizations"][0]["id"], c.project
        api = c.call("POST","projects",dict(name="API",framework="opentelemetry"),status=201,scoped=True)
        self.api = api["id"]
        self.send("traces",spans("shop",(SHOP,1,0,3,"POST /pay",1000,{})),c.ingest)
        self.send("traces",spans("api",(SHOP,2,1,2,"POST /pay",800,{}),
            (SHOP,3,2,3,"SELECT",1,dict(db__system__name="postgresql",server__address="pg")),
            (HEALTH,4,0,2,"GET /health",1,{})),api["token"])
        self.send("logs",records("shop",(9,"clicked pay")),c.ingest)
        self.send("logs",records("api",(17,"payment refused"),(9,"payment accepted")),api["token"])

    def send(self, signal, data, token):
        self.c.call("POST","otel/v1/"+signal,data,token=token)

    def read(self, path, code=200, credential=None, **options):
        body = dict(WINDOW,pagination=dict(page=1,pageSize=20)) | options
        return self.c.call("POST",f"organizations/{self.organization}/overview/{path}",body,status=code,token=credential)

    def refused(self, path, reason, **options):
        self.assertIn(reason,self.read(path,422,**options)["error"])

    def test_access(self):
        self.read("logs",401,"nonsense")
        for path in ("logs","logs/histogram","traces","service-map"):
            with self.subTest(path=path):
                self.read(path,403,self.outsider)
                self.refused(path,"does not belong to this organization",projectIds=[self.foreign])
                self.refused(path,"range",fromDate=None)
                self.refused(path,"end",fromDate=WINDOW["toDate"],toDate=WINDOW["fromDate"])
                self.read(path,projectIds=None)
                self.read(path,400,projectIds=["x"])

    def test_agents_cannot_read(self):
        token = self.c.call("POST","personal-access-tokens",dict(name="Agent"),status=201)["token"]
        for path in ("logs","logs/histogram","traces","service-map"):
            self.read(path,403,token)

    def test_logs(self):
        found = self.read("logs")
        self.assertEqual(found["pagination"],dict(page=1,pageSize=20,total=3,totalPages=1))
        self.assertEqual({row["projectId"] for row in found["data"]},{self.web,self.api})
        row, = self.read("logs",search="payment",minSeverity=17)["data"]
        self.assertEqual((row["body"],row["projectId"]),("payment refused",self.api))
        self.assertEqual(self.read("logs",projectIds=[self.web])["pagination"]["total"],1)
        page = self.read("logs",sortDirection="asc",pagination=dict(page=3,pageSize=1))
        self.assertEqual((page["data"][0]["body"],page["pagination"]["totalPages"]),("payment accepted",3))

    def test_histogram(self):
        volume = self.read("logs/histogram",projectIds=[self.web])
        self.assertEqual(volume["total"],1)
        self.assertEqual(volume["projectCounts"],{self.web:1,self.api:2})
        self.assertEqual(sum(bucket["error"] for bucket in self.read("logs/histogram")["buckets"]),1)

    def test_paging_ends(self):
        for path in ("logs","traces"):
            self.assertEqual(self.read(path,pagination=dict(page=500,pageSize=20))["data"],[])
            self.refused(path,"Only the first 10000 rows",pagination=dict(page=501,pageSize=20))

    def test_traces(self):
        found = self.read("traces")
        self.assertEqual(found["pagination"]["total"],1)
        trace, = found["data"]
        self.assertEqual((trace["traceId"],trace["projectId"]),(SHOP,self.web))
        self.assertEqual({part["projectId"] for part in trace["parts"]},{self.web,self.api})
        def ids(**options):
            return [row["traceId"] for row in self.read("traces",**{"scope":"all",**options})["data"]]
        self.assertEqual(ids(orderBy="duration"),[SHOP,HEALTH])
        self.assertEqual(ids(minDurationMs=500),[SHOP])
        self.assertEqual(ids(maxDurationMs=500),[HEALTH])
        self.assertEqual(ids(search="health"),[HEALTH])
        self.assertEqual(ids(serviceName="shop"),[SHOP])
        self.assertEqual(ids(throughProjectId=self.web),[SHOP])
        self.assertEqual(ids(traceId=HEALTH.upper()),[HEALTH])
        self.assertEqual(ids(status="error"),[])
        self.assertEqual(ids(projectIds=[self.web]),[SHOP])

    def test_trace_filters_are_checked(self):
        for reason, options in [
            ("Unknown scope",dict(scope="some")),("Unknown status",dict(status="odd")),
            ("Unknown order",dict(orderBy="name")),("32 hexadecimal",dict(traceId="xyz")),
            ("non-negative",dict(minDurationMs=-1)),("non-negative",dict(maxDurationMs=1e300)),
            ("at least the minimum",dict(minDurationMs=9,maxDurationMs=5)),
            ("does not belong",dict(throughProjectId=self.foreign)),
            ("at most 31 days",dict(fromDate=iso(AT-40*86400)))]:
            with self.subTest(options=options):
                self.refused("traces",reason,**options)

    def test_service_map(self):
        found = self.read("service-map")
        self.assertEqual(sorted(node["name"] for node in found["nodes"]),["api","pg","shop"])
        self.assertEqual(len(found["edges"]),2)
        self.assertNotIn("secret",str(found))

    def test_trace_service_map(self):
        def read(project, at=iso(AT), trace=SHOP, status=200):
            path = f"spans/traces/{trace}/service-map?projectId={project}" + (f"&at={at}" if at else "")
            return self.c.call("GET",path,status=status)
        # The whole trace, whichever of its projects it is opened in.
        for project in (self.web,self.api):
            self.assertEqual(len(read(project)["nodes"]),3)
        for unknown in ("12"*16,SECRET):
            self.assertEqual(read(self.web,trace=unknown)["nodes"],[])
        read(self.web,trace="xyz",status=400)
        read(self.web,at="",status=400)
        read(self.foreign,status=403)


if __name__ == "__main__":
    unittest.main()
