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
    if "--bench" in sys.argv:
        Traces("bench").debug()
    else:
        unittest.main(verbosity=2)
