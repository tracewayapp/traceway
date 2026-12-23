import statistics
import sys
import time
import unittest
from server import AT, WINDOW, PAGE, TRACE, fresh, iso, logs


def batch():
    def span(i, kind, name, ms, parent=""):
        item = dict(traceId=TRACE, spanId=f"{i:016x}", kind=kind, name=name,
                    startTimeUnixNano=str(AT*10**9+i*10**6),
                    endTimeUnixNano=str(AT*10**9+(i+ms)*10**6))
        if parent:
            item["parentSpanId"] = f"{parent:016x}"
        return item
    root = span(1, 2, "request", 80)
    root["attributes"] = [dict(key=k,value=dict(stringValue=v)) for k,v in [
        ("http.request.method","GET"),("http.route","/items"),("traceway.debug_ids","hidden")]]
    sql = span(2, 3, "SELECT", 20, 1)
    sql["attributes"] = [dict(key="db.statement", value=dict(stringValue="SELECT 1"))]
    child = span(3, 2, "nested", 10, 1)
    child["attributes"] = root["attributes"]
    items = [root,sql,child,span(4,5,"job",5),span(0,1,"invalid",1)]
    return dict(resourceSpans=[dict(resource=logs(1)["resourceLogs"][0]["resource"],
        scopeSpans=[dict(scope=dict(name="checkout"),spans=items)])])


class Traces(unittest.TestCase):
    def setUp(self):
        self.c=self.enterContext(fresh())
        self.c.register()

    def post(self,path,**extra):
        return self.c.call("POST",path,dict(WINDOW,**PAGE,**extra),scoped=True)

    def send(self):
        return self.c.call("POST","otel/v1/traces",batch(),token=self.c.ingest)

    def test_promotions(self):
        self.assertEqual(self.send()["partialSuccess"]["rejectedSpans"], "1")
        endpoint, = self.post("endpoints/grouped")["data"]
        self.assertEqual((endpoint["endpoint"], endpoint["p95Duration"], endpoint["count"]),
                         ("GET /items", 80000000, 1))
        task, = self.post("tasks/grouped")["data"]
        self.assertEqual((task["taskName"],task["count"]), ("job",1))
        self.send()
        self.assertEqual(self.post("spans/search")["pagination"]["total"],4)
        self.assertEqual(self.post("endpoints/grouped")["data"][0]["count"],2)

    def test_key_order(self):
        """Objects carry Go's field order (and only Go's fields: a span has no status message)."""
        spans = batch()
        spans["resourceSpans"][0]["scopeSpans"][0]["spans"][0]["status"] = dict(code=2, message="boom")
        self.c.call("POST", "otel/v1/traces", spans, token=self.c.ingest)
        span = ["projectId", "traceId", "spanId", "parentSpanId", "name", "startTime", "duration", "recordedAt",
                "spanKind", "statusCode", "serviceName", "scopeName", "attributes", "attributesOmitted",
                "dbStatement", "httpStatus"]
        def check(row, order):
            self.assertEqual(list(row), [k for k in order if k in row])
            self.assertLessEqual(set(row), set(order))
        found = self.post("spans/search")
        self.assertEqual(list(found), ["data", "pagination", "services"])
        for row in found["data"]:
            check(row, span)
        graph = self.c.call("GET", f"spans/traces/{TRACE}?at="+iso(AT), scoped=True)
        self.assertEqual(list(graph), ["spanGraphStatus", "spans", "projects"])
        for row in graph["spans"]:
            check(row, span)
        check(self.post("endpoints/grouped")["data"][0], ["endpoint", "count", "p50Duration", "p95Duration",
            "p99Duration", "avgDuration", "lastSeen", "impact", "impactReason", "isStream", "hasRoot", "hasNonRoot"])
        check(self.post("tasks/grouped")["data"][0], ["taskName", "count", "p50Duration", "p95Duration",
            "avgDuration", "lastSeen", "hasRoot", "hasNonRoot"])
        run = ["id", "projectId", "endpoint", "taskName", "duration", "recordedAt", "statusCode", "bodySize",
               "clientIP", "attributes", "appVersion", "serverName", "traceId", "spanId", "parentSpanId",
               "isStream", "isRoot"]
        check(self.post("endpoints")["data"][0], run)
        check(self.post("tasks")["data"][0], run)

    def test_graph(self):
        self.send()
        url=f"spans/traces/{TRACE}"
        graph=self.c.call("GET",url+"?at="+iso(AT),scoped=True)
        self.assertEqual(graph["spanGraphStatus"]["state"],"complete")
        self.assertEqual([r["name"] for r in graph["spans"]],["request","SELECT","nested","job"])
        self.assertEqual(graph["spans"][1]["dbStatement"],"SELECT 1")
        self.assertEqual(graph["spans"][1]["parentSpanId"],graph["spans"][0]["spanId"])
        attrs=self.c.call("GET",url+f"/spans/{1:016x}/attributes?at="+iso(AT),scoped=True)
        self.assertEqual(attrs["attributes"],{"http.route":"/items","http.request.method":"GET"})
        self.c.call("GET",url+"?at="+iso(AT-90000),scoped=True,status=404)

    def test_outline(self):
        data = batch()
        items = data["resourceSpans"][0]["scopeSpans"][0]["spans"]
        items[1]["attributes"].append(dict(key="db.query.text",value=dict(stringValue="Q"*241)))
        items[0]["attributes"].append(dict(key="http.response.status_code",value=dict(intValue="403")))
        self.c.call("POST","otel/v1/traces",data,token=self.c.ingest)
        url = f"spans/traces/{TRACE}?at={iso(AT)}"
        rows = self.c.call("GET",url,scoped=True)["spans"]
        self.assertEqual(rows[1]["dbStatement"],"Q"*240)
        self.assertEqual(rows[0]["httpStatus"],"403")
        self.assertFalse(any("attributes" in s for s in rows))
        small = dict(items[1],name="work",attributes=[])
        for first in range(5,20005,4000):
            items[:] = [dict(small,spanId=f"{i:016x}") for i in range(first,first+4000)]
            items[-1].update(name="late error",status=dict(code=2))
            self.c.call("POST","otel/v1/traces",data,token=self.c.ingest)
        graph = self.c.call("GET",url,scoped=True)
        self.assertEqual(graph["spanGraphStatus"],dict(state="partial",reasons=["row_limit","most_important"]))
        self.assertEqual(len(graph["spans"]),20000)
        self.assertEqual(sum(r["name"]=="late error" for r in graph["spans"]),5)
        self.assertIn("request",[r["name"] for r in graph["spans"]])

    def test_raw(self):
        import gzip
        self.send()
        path = f"otel/spans/{TRACE.upper()}/{1:016x}"
        url = path + "?at=" + iso(AT)
        raw = self.c.call("GET", url, scoped=True)
        self.assertIn(b"traceway.debug_ids", raw)
        self.assertIn(b"request", raw)
        self.assertNotIn(b"SELECT 1", raw)
        self.c.call("GET", path, scoped=True, status=400)
        self.c.call("GET", path + "?at=" + iso(AT + 90000), scoped=True, status=404)
        self.c.call("GET", f"otel/spans/{TRACE}/bad?at=" + iso(AT), scoped=True, status=400)
        second = self.c.call("POST", "projects", dict(name="Other", framework="gin"),
                             scoped=True, status=201)
        self.c.project = second["id"]
        self.c.call("GET", url, scoped=True, status=404)
        self.c.call("POST", "otel/v1/traces", gzip.compress(raw), token=second["token"],
                    headers={"Content-Type":"application/x-protobuf","Content-Encoding":"gzip"})
        row, = self.post("spans/search")["data"]
        self.assertEqual(row["name"], "request")
        self.assertEqual(self.c.call("GET", url, scoped=True), raw)

    def test_order(self):
        data = batch()
        root = data["resourceSpans"][0]["scopeSpans"][0]["spans"][0]
        root["startTimeUnixNano"] = str(AT * 10**9)
        self.c.call("POST", "otel/v1/traces", data, token=self.c.ingest)
        result = self.c.call("GET", f"spans/traces/{TRACE}?at=" + iso(AT), scoped=True)
        self.assertEqual(result["spans"][0]["name"], "request")

    def test_subsecond_starts(self):
        """Spans of one second keep their own start and order, whatever their ids are."""
        data = batch()
        names = ["first", "second", "third"]
        data["resourceSpans"][0]["scopeSpans"][0]["spans"] = [dict(
            traceId=TRACE, spanId=f"{9-i:016x}", kind=1, name=name, startTimeUnixNano=str(AT*10**9+(i+1)*123456789),
            endTimeUnixNano=str(AT*10**9+(i+1)*123456789+5*10**6)) for i, name in enumerate(names)]
        self.c.call("POST", "otel/v1/traces", data, token=self.c.ingest)
        starts = [f"{iso(AT)[:-1]}.{(i+1)*123456789:09}Z" for i in range(3)]
        graph = self.c.call("GET", f"spans/traces/{TRACE}?at=" + iso(AT), scoped=True)["spans"]
        self.assertEqual([(s["name"], s["startTime"]) for s in graph], list(zip(names, starts)))
        for order, want in [("start_time asc", names), ("start_time desc", names[::-1]),
                            ("duration desc", names[::-1])]:
            found = self.post("spans/search", orderBy=order)["data"]
            self.assertEqual([s["name"] for s in found], want, order)

    def test_open_range(self):
        """A body without `fromDate` reads from the beginning."""
        self.send()
        body = dict(toDate=iso(AT+60), pagination=dict(page=1, pageSize=10))
        for path in ("endpoints", "endpoints/grouped", "logs", "tasks", "exception-stack-traces", "sessions"):
            with self.subTest(path=path):
                found = self.c.call("POST", path, body, scoped=True)["pagination"]["total"]
                if path.startswith("endpoints"):
                    self.assertGreater(found, 0)

    def raw_bench(self):
        self.send()
        path = f"otel/spans/{TRACE}/{1:016x}?at=" + iso(AT)
        samples = []
        for _ in range(110):
            start = time.perf_counter_ns()
            self.c.call("GET", path, scoped=True)
            samples.append((time.perf_counter_ns()-start)/1000)
        print(statistics.median(samples[10:]), sorted(samples[10:])[94])

    def test_search(self):
        self.send()
        for filters,n in [(dict(name="lect"),1),(dict(kind=2),2),(dict(traceId=TRACE),4),
                          (dict(minDurationMs=20),2),(dict(attributeFilters=[
                              dict(key="http.route",exists=True,exclude=True)]),2)]:
            result=self.post("spans/search",**filters)
            self.assertEqual(len(result["data"]),n)
            self.assertEqual(result["services"],["orders"])
        for bad in [dict(kind=9),dict(traceId="bad"),dict(fromDate=iso(AT-32*86400)),
                    dict(attributeFilters=[dict(key="x")]),dict(minDurationMs=-1)]:
            self.c.call("POST","spans/search",{**WINDOW,**PAGE,**bad},status=422,scoped=True)

    def bench(self):
        for name,fn in [("ingest",self.send),("search",lambda:self.post("spans/search"))]:
            samples=[]
            for _ in range(55):
                start=time.perf_counter_ns()
                fn()
                samples.append((time.perf_counter_ns()-start)/1000)
            print(name,statistics.median(samples[5:]),sorted(samples[5:])[47])
        self.assertEqual(self.post("spans/search")["pagination"]["total"],4)

if __name__ == "__main__":
    if "--raw-bench" in sys.argv:
        Traces("raw_bench").debug()
    elif "--bench" in sys.argv:
        Traces("bench").debug()
    else:
        unittest.main(verbosity=2)
