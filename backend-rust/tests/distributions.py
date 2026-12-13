import time
import unittest
from server import AT,iso,fresh


def payload(n=1):
    attrs=[dict(key="route",value=dict(stringValue="pay"))]
    def common():
        return dict(timeUnixNano=str((AT+n)*10**9),attributes=attrs,count=str(4*n),sum=12*n,min=1,max=6)
    explicit=dict(common(),explicitBounds=[2,4],bucketCounts=[str(n),str(n*2),str(n)])
    exponential=dict(common(),scale=0,positive=dict(offset=0,bucketCounts=[str(n),str(n*2),str(n)]))
    rows=[dict(name="latency",unit="ms",histogram=dict(aggregationTemporality=1,dataPoints=[explicit])),
          dict(name="elapsed",unit="ms",exponentialHistogram=dict(aggregationTemporality=2,dataPoints=[exponential]))]
    return dict(resourceMetrics=[dict(scopeMetrics=[dict(metrics=rows)])])


class Distributions(unittest.TestCase):
    def setUp(self):
        self.c=self.enterContext(fresh())
        self.org=self.c.register()['organizations'][0]['id']

    def test_histograms(self):
        for i in [1,2]:
            self.c.call("POST","otel/v1/metrics",payload(i),token=self.c.ingest)
        def query(name,agg,**fields):
            return self.c.call("POST","metrics/query",{"from":iso(AT-120),"to":iso(AT+120),
                    "wholeRange":True,"queries":[dict(name=name,aggregation=agg,**fields)]},
                    scoped=True)["results"][0]
        self.assertEqual(query("latency.avg","avg")["series"]["__all__"][0]["value"],3)
        for _ in range(60):
            result=query("latency","count")
            if result["series"].get("__all__") and result["series"]["__all__"][0]["value"]==12:
                break
            time.sleep(.2)
        self.assertEqual(result["series"]["__all__"][0]["value"],12)
        for name,count,p95 in [("elapsed",4,5.559672879369348),("latency",12,5.098242509277048)]:
            for agg,value in dict(min=1,max=6,avg=3,sum=count*3,count=count,p50=2.7085110938737853,p95=p95,good_ratio=.75).items():
                result=query(name,agg,groupBy="route",threshold=4)
                self.assertAlmostEqual(result["series"]["pay"][0]["value"],value)
                self.assertEqual(result["unit"],dict(count="count",good_ratio="1").get(agg,"ms"))
        names={v["name"]:v for v in self.c.call("GET","metrics/discover",scoped=True)["metrics"]}
        self.assertEqual(names["elapsed"],dict(name="elapsed",unit="ms",metricType="histogram",tagKeys=["route"]))
        self.assertEqual(names["latency.count"]["metricType"],"counter")
        org=self.c.call("GET",f"metrics/discover/org?organizationId={self.org}")
        self.assertEqual({v["name"] for v in org["metrics"]},set(names))
        self.assertEqual(org["metrics"][0]["projectIds"],[self.c.project])
        result=self.c.call("PUT","metrics/registry",dict(name="latency",unit="seconds",description="Test",metricType="counter"),scoped=True)
        self.assertEqual(result["metricType"],"histogram")
        self.assertEqual(result["unit"],"seconds")
        self.assertEqual(self.c.call("POST","metrics/exemplars",{"from":iso(AT-120),"to":iso(AT+120),"name":"latency"},scoped=True),{"exemplars":[]})
        self.c.call("POST","otel/v1/metrics",payload(1),token=self.c.ingest)
        for _ in range(60):
            result=query("elapsed","count")["series"]["__all__"][0]["value"]
            if result==8:
                break
            time.sleep(.2)
        self.assertEqual(result,8)


if __name__=="__main__":
    unittest.main()
