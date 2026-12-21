"""Cross-runtime PromQL and LogQL query tests."""
import base64
import statistics
import sys
import time
import unittest
from urllib.parse import urlencode

from server import AT, fresh, iso, logs, metrics


class Queries(unittest.TestCase):
    def setUp(self):
        self.c = self.enterContext(fresh())
        self.c.register()
        self.c.call("POST", "otel/v1/logs", logs(3), token=self.c.ingest)
        self.c.call("POST", "otel/v1/metrics", metrics(), token=self.c.ingest)

    def api(self, endpoint, query=None, *, status=200, post=False, **kw):
        base = f"prometheus/{self.c.project}/api/v1/" if self.kind == "promql" else f"loki/{self.c.project}/loki/api/v1/"
        args = dict(start=AT, end=AT+3, step=1, time=AT+2, **kw)
        if query is not None:
            args["query"] = query
        if post:
            cred = base64.b64encode(("user:"+self.c.token).encode()).decode()
            result = self.c.call("POST", base+endpoint, urlencode(args).encode(), status=status, token="",
                        headers={"Authorization":"Basic "+cred, "Content-Type":"application/x-www-form-urlencoded"})
        else:
            result = self.c.call("GET", base+endpoint+"?"+urlencode(args), status=status)
        if status == 200:
            self.assertEqual(result["status"], "success")
            return result["data"]

    def widget(self, query):
        body = {"from":iso(AT), "to":iso(AT+3), "wholeRange":True,
                "queries":[dict(type=self.kind, query=query)]}
        return self.c.call("POST", "metrics/query", body, scoped=True)["results"][0]["series"]

    def test_unwrap_conversions(self):
        """unwrap reads numbers as strconv.ParseFloat (hexadecimal included), bytes as go-humanize and
        durations as time.ParseDuration then Prometheus' units, and a refusal names the parser's error."""
        self.kind = "logql"
        values = ["0x1p4", "0x10", "1.5KiB", "2,048 kb", "5 XB", "1d", "1h30m", "-1.5s", "90"]
        rows = [dict(timeUnixNano=str((AT - 60 + i) * 10**9), severityNumber=9,
                     body=dict(stringValue=f'v="{v}" i={i}')) for i, v in enumerate(values)]
        self.c.call("POST", "otel/v1/logs", dict(resourceLogs=[dict(
            resource=dict(attributes=[dict(key="service.name", value=dict(stringValue="u"))]),
            scopeLogs=[dict(scope=dict(name="s"), logRecords=rows)])]), token=self.c.ingest)
        for value, conversion, expected in [
            ("0x1p4", "", "16"), ("1.5KiB", "bytes", "1536"), ("2,048 kb", "bytes", "2048000"),
            ("1d", "duration", "86400"), ("1h30m", "duration", "5400"), ("-1.5s", "duration", "-1.5"),
            ("0x10", "", 'strconv.ParseFloat: parsing "0x10": invalid syntax'),
            ("5 XB", "bytes", "unhandled size name: xb"),
            ("90", "duration", 'not a valid duration string: "90"'),
            ("0x1p4", "duration", 'unknown unit "x" in duration "0x1p4"')]:
            unwrap = f"{conversion}(v)" if conversion else "v"
            q = f'sum_over_time({{service_name="u"}} | logfmt | i="{values.index(value)}" | unwrap {unwrap} [1h])'
            if expected[0].isdigit() or expected[0] == "-":
                self.assertEqual(self.api("query", q)["result"][0]["value"][1], expected, value)
            else:
                body = self.c.call("GET", f"loki/{self.c.project}/loki/api/v1/query?" + urlencode(
                    dict(query=q, time=AT + 2)), status=400)
                self.assertIn(f"'SampleExtractionErr' ({expected})", body.decode(), value)

    def test_format_query(self):
        """format_query prints as Prometheus' Pretty: normalized, over 100 characters split over lines."""
        self.kind = "promql"
        long = "sum(rate(" + "a" * 60 + "[5m])) / sum(rate(" + "b" * 60 + "[5m]))"
        for query, printed in [
            ("temp[0.0001]", "temp[0s]"),
            ("rate(temp[0.0001] smoothed)", "rate(temp[0s] smoothed)"),
            ("vector(Inf)", "vector(+Inf)"),
            ("temp offset nan", "temp offset --106751d23h47m16s854ms"),
            ("sum without (a,b) (temp)", "sum without (a, b) (temp)"),
            ("temp + ignoring(b) group_left(c) temp", "temp + ignoring (b) group_left (c) temp"),
            ("temp @ 1700000000", "temp @ 1700000000.000"),
            ("+temp", "+temp"), ("-(+temp)", "-(+temp)"), ("+5m", "5m"), (" offset -1m", "offset - 1m"),
            ("temp > -1h30m", "temp > -1h30m"), ('count_values("\\xff", temp)', 'count_values("\\xff", temp)'),
            ('temp{a="\\xff"}', 'temp{a="\\xff"}'),
            ("histogram_quantile(0.9,sum by(route)(rate(latency[6m])))",
             "histogram_quantile(0.9, sum by (route) (rate(latency[6m])))"),
            (long, "  sum(rate(" + "a" * 60 + "[5m]))\n/\n  sum(rate(" + "b" * 60 + "[5m]))"),
        ]:
            self.assertEqual(self.api("format_query", query), printed, query)

    def test_promql(self):
        self.kind = "promql"
        labels = dict(__name__="temp", room="A", server_name="orders")
        self.assertEqual(self.api("status/buildinfo")["version"],"3.16.0")
        for post in (True,False):
            self.assertEqual(self.api("format_query","temp+1",post=post),"temp + 1")
            self.assertEqual(self.api("query_exemplars","temp",post=post),[])
        self.assertEqual(self.api("labels",post=True), sorted(labels))
        self.assertEqual(self.api("series",post=True,**{"match[]":"temp"}), [labels])
        self.assertEqual(len(self.api("query_range","temp",post=True)["result"][0]["values"]),4)
        self.assertEqual(self.api("labels"), sorted(labels))
        self.assertEqual(self.api("series", **{"match[]":"temp"}), [labels])
        self.assertEqual(self.api("label/room/values"), ["A"])
        self.assertEqual(self.api("metadata")["temp"], [dict(type="gauge", help="", unit="C")])
        q = 'sum by(room)(temp{server_name=~"ord.+"})'
        self.assertEqual(self.api("query", q, post=True)["result"], [dict(metric={"room":"A"},value=[AT+2,"2"])])
        self.assertEqual(self.api("query_range", q, projectId="wrong")["result"][0]["values"],
                         [[AT, "0"],[AT+1,"1"],[AT+2,"2"],[AT+3,"2"]])
        self.assertEqual(self.api("query","rate(temp[1m])")["result"][0]["value"], [AT+2,str(2/60)])
        self.assertEqual(self.widget(q), {'{room="A"}':[dict(timestamp=iso(AT+3),value=2)]})
        self.api("query", "sum(", status=400)

    def test_loki_drilldown(self):
        """Grafana's Logs Drilldown endpoints answer empty, as Go's do."""
        stats = {"summary": dict.fromkeys(["bytesProcessedPerSecond", "execTime", "linesProcessedPerSecond",
                                           "totalBytesProcessed", "totalEntriesReturned", "totalLinesProcessed"], 0)}
        args = urlencode(dict(query='{service_name=~".+"}', start=AT, end=AT+3, step=1))
        for endpoint, expected in [("detected_labels", {"detectedLabels": []}),
                                   ("index/volume", {"status": "success", "data": {"resultType": "vector", "result": [], "stats": stats}}),
                                   ("index/volume_range", {"status": "success", "data": {"resultType": "matrix", "result": [], "stats": stats}}),
                                   ("patterns", {"status": "success", "data": []})]:
            with self.subTest(endpoint=endpoint):
                self.assertEqual(self.c.call("GET", f"loki/{self.c.project}/loki/api/v1/{endpoint}?{args}"), expected)

    def raw(self, path, token=None, headers=None):
        auth = self.c.token if token is None else token
        self.c.conn.request("GET", "/api/" + path, headers={**({"Authorization": "Bearer " + auth} if auth else {}), **(headers or {})})
        r = self.c.conn.getresponse()
        return r.status, r.read().decode()

    def test_key_order(self):
        """Objects are written in Go's order: a handler's Prometheus error in the response struct's order,
        the middleware's as a sorted map, Loki's gin.H answers sorted."""
        p = self.c.project
        prom, loki = f"prometheus/{p}/api/v1/", f"loki/{p}/loki/api/v1/"
        for path, token, expected in [
            (prom + "query?query=up", "", (401, '{"error":"Unauthorized","errorType":"unauthorized","status":"error"}')),
            ("prometheus/00000000-0000-0000-0000-000000000001/api/v1/labels", None,
             (403, '{"error":"Access denied","errorType":"forbidden","status":"error"}')),
            (prom + "query?query=up(", None,
             (400, '{"status":"error","errorType":"bad_data","error":"1:4: parse error: unclosed left parenthesis"}')),
            (loki + "patterns", None, (200, '{"data":[],"status":"success"}')),
        ]:
            with self.subTest(path=path):
                self.assertEqual(self.raw(path, token), expected)
        status, body = self.raw(prom + "metadata")
        self.assertEqual(status, 200)
        self.assertIn('"temp":[{"type":"gauge","help":"","unit":"C"}]', body)
        args = urlencode(dict(query='{service_name=~".+"}', start=AT, end=AT+3))
        status, body = self.raw(loki + "detected_fields?" + args)
        self.assertEqual(status, 200)
        self.assertTrue(body.startswith('{"fields":') and '"limit":' in body, body)
        status, body = self.raw(loki + "query_range?" + args, headers={"X-Loki-Response-Encoding-Flags": "categorize-labels"})
        self.assertTrue(body.startswith('{"status":"success","data":{"encodingFlags":'), body[:200])

    def test_promql_infos(self):
        self.kind = "promql"
        info = 'PromQL info: metric might not be a counter, name does not end in _total/_sum/_count/_bucket: "temp" ({})'
        for query, position in [("rate(temp[1m])", "1:6"), ("sum(increase(temp[1m]))", "1:14"),
                                ("rate(temp[1m]) + increase(temp[1m])", "1:27"), ("1 +\n\n rate( temp[1m] )", "3:5"),
                                ("1 +\r\nrate(temp[1m])", "2:5"), ("irate(temp[1m])", None), ("rate(missing[1m])", None)]:
            for endpoint in ["query", "query_range"]:
                args = dict(start=AT, end=AT+3, step=1, time=AT+2, query=query)
                reply = self.c.call("GET", f"prometheus/{self.c.project}/api/v1/{endpoint}?"+urlencode(args))
                with self.subTest(query=query, endpoint=endpoint):
                    self.assertEqual(reply.get("infos"), position and [info.format(position)])

    def test_promql_operators(self):
        self.kind = "promql"
        labels = dict(__name__="temp", room="A", server_name="orders")
        tags = dict(room="A",server_name="orders")
        for q,metric,value in [
            ("temp > 1",labels,"2"),("temp < bool 1",tags,"0"),("1 < temp",labels,"2"),
            ("temp / on(room) group_left sum by(room)(temp)",tags,"1"),
            ("sum by(room)(temp) - on(room) group_right temp",tags,"0"),
            ("temp + ignoring(server_name) sum by(room)(temp)",dict(room="A"),"4"),
            ("temp and on(room) sum by(room)(temp)",labels,"2"),
            ("temp or temp",labels,"2"),("temp unless absent_metric",labels,"2"),
            ("temp offset 1s",labels,"1"),("clamp_max(temp,1)",tags,"1"),
            ("quantile_over_time(0.75,temp[1m])",tags,"1.5")]:
            with self.subTest(q=q):
                self.assertEqual(self.api("query",q)["result"],[dict(metric=metric,value=[AT+2,value])])
        self.assertEqual(self.api("query","temp > 2")["result"], [])
        self.assertEqual(self.api("query","temp unless temp")["result"], [])

    def test_logql(self):
        self.kind = "logql"
        stream = '{service_name="orders"}'
        self.assertEqual(self.api("labels"), ["detected_level","service_name"])
        self.assertEqual(self.api("series", **{"match[]":stream}), [{"service_name":"orders"}])
        self.assertEqual(self.api("label/region/values"), ["South"])
        self.assertEqual(self.api("label"),self.api("labels",post=True))
        self.assertEqual(self.api("series",post=True,**{"match[]":stream}),[{"service_name":"orders"}])
        self.assertEqual(self.c.call("GET",f"loki/{self.c.project}/loki/api/v1/status/buildinfo")["version"],"3.4.0")
        lines = self.api("query_range", stream+' |= "Order 2"', post=True)
        self.assertEqual(lines["resultType"], "streams")
        self.assertEqual(lines["result"][0]["values"], [[str((AT+2)*10**9),"Order 2"]])
        self.assertEqual(lines["result"][0]["stream"]["detected_level"], "error")
        self.api("query", stream, status=400)
        q = 'sum(count_over_time('+stream+'[1m]))'
        self.assertEqual(self.api("query",q,post=True)["result"],self.api("query",q)["result"])
        self.assertEqual(self.api("query", q)["result"], [dict(metric={}, value=[AT+2,"3"])])
        self.assertEqual(self.api("query_range", q)["result"][0]["values"],
                         [[AT,"1"], [AT+1,"2"], [AT+2,"3"], [AT+3,"3"]])
        self.assertEqual(self.widget(q), {"__all__":[dict(timestamp=iso(AT+3), value=3)]})

    def test_logql_pipelines(self):
        self.kind="logql"
        stream = '{service_name="orders"}'
        for stage, expected in [
            ('| regexp "Order (?P<order_id>[0-9]+)" | order_id="2"', "Order 2"),
            ('| ms >= 2 | line_format "{{.region}}: {{.ms}}"', "South: 2"),
            ('|~ "Order (1|2)" != "1"', "Order 2"),
            ('| logfmt | ms = "2"', "Order 2")]:
            with self.subTest(stage=stage):
                line, = self.api("query_range", stream+" "+stage)["result"]
                self.assertEqual(line["values"],[[str((AT+2)*10**9),expected]])
        q='sum(sum_over_time('+stream+' | unwrap ms [1m]))'
        self.assertEqual(self.api("query", q)["result"],[dict(metric={},value=[AT+2,"3"])])

    def bench(self):
        for self.kind, q in [("promql","sum by(room)(temp)"), ("logql",'sum(count_over_time({service_name="orders"}[1m]))')]:
            samples = []
            for i in range(110):
                start = time.perf_counter_ns()
                self.assertTrue(self.api("query_range", q)["result"])
                if i >= 10:
                    samples.append((time.perf_counter_ns()-start)/1000)
            print(self.kind, statistics.median(samples), sorted(samples)[94])


if __name__ == "__main__":
    if "--bench" in sys.argv:
        Queries("bench").debug()
    else:
        unittest.main()
