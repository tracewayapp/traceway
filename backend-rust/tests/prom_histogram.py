"""Prometheus native histogram HTTP samples and reduction into chartable numbers."""
import time
import unittest
from urllib.parse import urlencode

from distributions import payload
from server import AT, fresh, iso


class Histograms(unittest.TestCase):
    def test_native(self):
        c = self.enterContext(fresh())
        c.register()
        at = AT // 60 * 60
        for n in range(1,5):
            data=payload(n)
            for metric in data["resourceMetrics"][0]["scopeMetrics"][0]["metrics"]:
                for field in metric.values():
                    if isinstance(field,dict):
                        field["dataPoints"][0]["timeUnixNano"]=str((at+n*60+5)*10**9)
            c.call("POST","otel/v1/metrics",data,token=c.ingest)

        def prom(query,**opts):
            args=urlencode(dict(query=query,**(opts or dict(time=at+300))))
            path="query_range" if opts else "query"
            return c.call("GET",f"prometheus/{c.project}/api/v1/{path}?{args}")["data"]["result"]

        for _ in range(150):
            result=prom("latency")
            if result and float(result[0]["histogram"][1]["count"])==40:
                break
            time.sleep(.1)
        item,=result
        self.assertEqual(item["metric"],dict(__name__="latency",route="pay"))
        stamp,hist=item["histogram"]
        self.assertEqual(stamp,at+300)
        self.assertEqual((hist["count"],hist["sum"]),("40","120"))
        self.assertEqual([bucket[3] for bucket in hist["buckets"]],["10","20","10"])
        self.assertEqual(prom('latency{route="cancel"}'),[])
        series,=prom("latency[6m]")
        self.assertEqual([(t-at,h["count"]) for t,h in series["histograms"]],[(120,"4"),(180,"12"),(240,"24"),(300,"40")])
        self.assertEqual(prom("latency",start=at,end=at+300,step=60),[series])
        for expr,expected in [
            ("histogram_count(latency)",40),
            ("histogram_count(increase(latency[6m]))",40),
            ("histogram_sum(rate(latency[6m]))",1/3),
            ("histogram_avg(rate(latency[6m]))",3),
            ("histogram_quantile(0.9,sum by(route)(rate(latency[6m])))",5.010657754496512),
            ("histogram_fraction(0,4,latency)",.75),
            ("histogram_stddev(latency)",1.2610289321865567),
        ]:
            with self.subTest(expr=expr):
                row,=prom(expr)
                self.assertEqual(row["metric"],dict(route="pay"))
                self.assertAlmostEqual(float(row["value"][1]),expected)
        body={"from":iso(at),"to":iso(at+300),"wholeRange":True,
              "queries":[dict(type="promql",query="histogram_count(latency)")]}
        chart=c.call("POST","metrics/query",body,scoped=True)["results"][0]["series"]
        self.assertEqual(next(iter(chart.values()))[0]["value"],40)
        body["queries"][0]["query"]="latency"
        c.call("POST","metrics/query",body,scoped=True,status=422)


if __name__=="__main__":
    unittest.main()
