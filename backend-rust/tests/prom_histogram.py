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
        shape=lambda rows:[(row["histogram"][1]["count"],row["histogram"][1]["sum"],len(row["histogram"][1]["buckets"])) for row in rows]
        for expr,expected in [
            ("latency + latency",("80","240",3)),
            ("latency - latency * 0.5",("20","60",3)),
            ("2 * latency",("80","240",3)),
            ("latency / 2",("20","60",3)),
            ("-latency",("-40","-120",3)),
            ("latency == latency",("40","120",3)),
            ("sum(latency) by (route) / 40",("1","3",3)),
        ]:
            with self.subTest(expr=expr):
                self.assertEqual(shape(prom(expr)),[expected])
        for expr in ["latency + 1","1 / latency","latency > latency","latency != latency","latency * on(route) group_left() latency",
                     "max(latency)","absent(latency)","absent_over_time(latency[6m])"]:
            with self.subTest(expr=expr):
                self.assertEqual(prom(expr),[])
        for expr,expected in [
            ("histogram_quantile(0.9, sum by(route)(rate(latency[6m])) * 2)",5.010657754496512),
            ("histogram_quantile(0.9, rate(latency[6m]) + rate(latency[6m]))",5.010657754496512),
            ("histogram_count(rate((latency[6m])))",1/9),
            ("latency == bool latency",1),
            ("count(latency)",1),
            ("absent(nope)",1),
            ("count_over_time(latency[6m])",4),
            ("present_over_time(latency[6m])",1),
        ]:
            with self.subTest(expr=expr):
                row,=prom(expr)
                self.assertAlmostEqual(float(row["value"][1]),expected)
        self.assertEqual(prom("(latency[6m])"),[series])
        body={"from":iso(at),"to":iso(at+300),"wholeRange":True,
              "queries":[dict(type="promql",query="histogram_count(latency)")]}
        chart=c.call("POST","metrics/query",body,scoped=True)["results"][0]["series"]
        self.assertEqual(next(iter(chart.values()))[0]["value"],40)
        body["queries"][0]["query"]="latency"
        c.call("POST","metrics/query",body,scoped=True,status=422)


class Notes(unittest.TestCase):
    """What Prometheus' engine tells about a query, and the queries that read histograms as they are."""
    def test_notes(self):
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
        def tags(**values):
            return [dict(key=k,value=dict(stringValue=v)) for k,v in values.items()]
        def buckets(name,counts):
            return dict(name=name,sum=dict(aggregationTemporality=2,isMonotonic=True,dataPoints=[
                dict(timeUnixNano=str((at+t*60)*10**9),asDouble=n*(t+1),attributes=tags(le=le))
                for t in range(6) for le,n in counts.items()]))
        temps=[dict(name=name,gauge=dict(dataPoints=[dict(timeUnixNano=str((at+t)*10**9),asDouble=t/100,attributes=tags(room="A"))
                                                      for t in (180,240,295)])) for name in ("temp","heat")]
        metrics=temps+[buckets("http_bucket",{"0.1":10,"0.5":30,"1":36,"+Inf":40}),
                       buckets("broken_bucket",{"0.1":30,"0.5":90,"1":84,"+Inf":120})]
        c.call("POST","otel/v1/metrics",dict(resourceMetrics=[dict(scopeMetrics=[dict(metrics=metrics)])]),token=c.ingest)

        def prom(query,status=200,**opts):
            args=urlencode(dict(query=query,**(opts or dict(time=at+300))))
            return c.call("GET",f"prometheus/{c.project}/api/v1/{'query_range' if opts else 'query'}?{args}",status=status)
        for _ in range(150):
            found=prom("latency")["data"]["result"]
            if found and found[0]["histogram"][1]["count"]=="40":
                break
            time.sleep(.1)

        binary="PromQL info: incompatible sample types encountered for binary operator "
        ignored="PromQL info: ignored histogram in "
        gauge="PromQL warning: this native histogram metric is not a gauge: "
        invalid="PromQL warning: quantile value should be between 0 and 1, got "
        for expr,infos,warnings in [
            ("latency + 1",[binary+'"+": histogram + float (1:1)'],[]),
            ("1 /  (latency)",[binary+'"/": float / histogram (1:1)'],[]),
            ("latency > bool 1",[binary+'">": histogram > float (1:1)'],[]),
            ("latency * on(route) latency",[binary+'"*": histogram * histogram (1:1)'],[]),
            ("sum(latency + 1)",[binary+'"+": histogram + float (1:5)'],[]),
            ("(latency+1) or (2+latency)",[binary+'"+": float + histogram (1:19)',binary+'"+": histogram + float (1:2)'],[]),
            ("(1+latency) or (2+latency)",[binary+'"+": float + histogram (1:19)'],[]),
            ("min((latency))",[ignored+"min aggregation (1:6)"],[]),
            ("topk by(route) (1, latency)",[ignored+"topk aggregation (1:1)"],[]),
            ("delta(latency[6m])",[],[gauge+'"latency" (1:7)']),
            ("quantile(2, temp)",[],[invalid+"2 (1:10)"]),
            ("histogram_quantile(-1, latency)",[],[invalid+"-1 (1:20)"]),
            ("histogram_quantile(0.5, temp)",[],['PromQL warning: bucket label "le" is missing or has a malformed value of "" (1:25)']),
            ("latency + latency",[],[]),
        ]:
            with self.subTest(expr=expr):
                reply=prom(expr)
                self.assertEqual((sorted(reply.get("infos",[])),reply.get("warnings",[])),(infos,warnings))
                if infos and "sum" not in expr:
                    self.assertEqual(reply["data"]["result"],[])
        self.assertIn("sort is ineffective for range queries",prom("sort(temp)",start=at+240,end=at+300,step=60)["warnings"][0])

        text="{count:40, sum:120, (1.414213562373095,1.5422108254079407]:10, (2.5936791093020193,2.82842712474619]:20, (4.756828460010884,5.187358218604039]:10}"
        for expr,expected in [
            ('count_values("v",latency)',[(dict(v=text),1)]),
            ('count_values by(route)("v",latency)',[(dict(route="pay",v=text),1)]),
            ("changes(latency[6m])",[(dict(route="pay"),3)]),
            ("resets(latency[6m])",[(dict(route="pay"),0)]),
            ("timestamp(latency)",[(dict(route="pay"),at+300)]),
            ("histogram_count(first_over_time(latency[6m]))",[(dict(route="pay"),4)]),
            ("histogram_count(increase((latency)[6m:1m]))",[(dict(route="pay"),40)]),
            ("histogram_count(increase(latency[2m] anchored))",[(dict(route="pay"),28)]),
            ('histogram_count(label_replace(latency,"to","$1","route","(.*)"))',[(dict(route="pay",to="pay"),40)]),
            ("histogram_quantile(0.75, latency)",[(dict(route="pay"),4.756828460010884)]),
            ("histogram_quantile(0.5, sum by(le)(rate(http_bucket[5m])))",[({},.3)]),
            ("histogram_quantile(0.95, http_bucket)",[({},1)]),
            ("histogram_fraction(0.1, 0.5, http_bucket)",[({},.5)]),
        ]:
            with self.subTest(expr=expr):
                rows=prom(expr)["data"]["result"]
                self.assertEqual([r["metric"] for r in rows],[m for m,_ in expected])
                for row,(_,value) in zip(rows,expected):
                    self.assertAlmostEqual(float(row["value"][1]),value)
        reply=prom("histogram_quantile(0.9, broken_bucket)")
        self.assertEqual([r["value"][1] for r in reply["data"]["result"]],["1"])
        self.assertRegex(reply["infos"][0],r"needed to be fixed for monotonicity .*from buckets 1 to 1, with a max diff of 36, over 1 samples .*\(1:25\)$")
        self.assertEqual(prom('abs({__name__=~"temp|heat"})',422)["error"],"vector cannot contain metrics with the same labelset")

        for pattern,rows in [("[A[]",1),(r"\QA\E",1),(r"\101",1),("[A&&B]",1),("[^A&&]",0),(r"\QA.\E",0)]:
            with self.subTest(pattern=pattern):
                self.assertEqual(len(prom("temp{room=~`%s`}"%pattern)["data"]["result"]),rows)
                self.assertEqual(len(prom("sum by(room)(temp{room!~`%s`})"%pattern)["data"]["result"]),1-rows)


if __name__=="__main__":
    unittest.main()
