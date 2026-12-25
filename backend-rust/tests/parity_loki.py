"""LogQL behaviours both servers share: widget filters and grid, parse checks,
limits, status codes, label kinds, metadata sampling and time parsing."""
import json
import time
import unittest
from urllib.parse import urlencode

from server import AT, fresh, iso

S = '{service_name="orders"}'
ALL = '{service_name=~".+"}'
CATEGORIZE = {"X-Loki-Response-Encoding-Flags": "categorize-labels"}


def record(i, body, attrs=None, severity=9):
    return dict(timeUnixNano=str((AT + i) * 10**9), severityNumber=severity, body=dict(stringValue=body),
                attributes=[dict(key=k, value=dict(stringValue=v)) for k, v in (attrs or {}).items()])


def batch(rows, resource=None, service="orders"):
    attrs = [dict(key="service.name", value=dict(stringValue=service))]
    attrs += [dict(key=k, value=dict(stringValue=v)) for k, v in (resource or {}).items()]
    return dict(resourceLogs=[dict(resource=dict(attributes=attrs),
                                   scopeLogs=[dict(scope=dict(name="s"), logRecords=rows)])])


class Loki(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.c = cls.enterClassContext(fresh())
        c = cls.c
        c.register()
        c.call("POST", "otel/v1/logs", batch([
            record(0, "Order 0", {"region": "South"}),
            record(1, "Order 1", {"region": "South"}),
            record(2, "Order 2", {"region": "North"}),
            record(3, '{"a":"1","b":{"c":2},"d":""}', {"__error__": "x", "trace.id": "tt"}),
            record(4, 'a=1 b= c="q"', {"region": "North"}, severity=0),
            record(6, '{"a.b":"1","a_b":"2"}', {"région": "W"}),
        ], resource={"region": "East"}), token=c.ingest)
        c.call("POST", "otel/v1/logs", batch([record(5, "Pay 1", {"region": "North"})], service="pay"), token=c.ingest)
        for _ in range(100):
            if sum(len(row["values"]) for row in cls.lines(ALL)) == 7:
                break
            time.sleep(.1)

    @classmethod
    def request(cls, endpoint, headers=None, **args):
        c = cls.c
        c.conn.request("GET", f"/api/loki/{c.project}/loki/api/v1/{endpoint}?" + urlencode(args),
                       headers={"Authorization": "Bearer " + c.token, **(headers or {})})
        r = c.conn.getresponse()
        raw = r.read()
        try:
            return r.status, json.loads(raw)
        except ValueError:
            return r.status, raw.decode()

    @classmethod
    def lines(cls, query, headers=None, **args):
        status, data = cls.request("query_range", headers, **{"query": query, "start": AT - 1, "end": AT + 10, **args})
        assert status == 200, data
        return data["data"]["result"]

    def metric(self, endpoint, query, **args):
        status, data = self.request(endpoint, query=query, **args)
        self.assertEqual(status, 200, data)
        return data["data"]

    def widget(self, source, **body):
        c = self.c
        payload = {"from": iso(AT - 60), "to": iso(AT + 90), "intervalMinutes": 1, "queries": [source], **body}
        c.conn.request("POST", f"/api/metrics/query?projectId={c.project}", json.dumps(payload),
                       {"Authorization": "Bearer " + c.token, "Content-Type": "application/json"})
        r = c.conn.getresponse()
        return r.status, json.loads(r.read())

    def test_widget_tag_filters_apply_to_every_line(self):
        query = 'sum(count_over_time(%s[10m]))' % ALL
        for filters, expected in [({"region": "North"}, 1), ({"server_name": "pay"}, 1),
                                  ({"region": "East"}, 2), ({"region": "East", "server_name": "pay"}, None),
                                  ({"region": "Nowhere"}, None)]:
            with self.subTest(filters=filters):
                status, data = self.widget(dict(type="logql", query=query, tagFilters=filters), wholeRange=True)
                self.assertEqual(status, 200, data)
                series = data["results"][0]["series"]
                if expected is None:
                    self.assertEqual(series, {})
                else:
                    self.assertEqual([p["value"] for p in series["__all__"]], [expected])

    def test_widget_auto_interval_and_grid(self):
        status, data = self.widget(dict(type="logql", query='sum(count_over_time(%s[$__auto]))' % S))
        self.assertEqual(status, 200, data)
        minute = (AT + 30) // 60 * 60
        self.assertEqual(data["results"][0]["series"], {"__all__": [dict(timestamp=iso(minute), value=6)]})
        status, data = self.widget(dict(type="logql", query='sum(count_over_time(%s[1m]))' % S),
                                   **{"from": iso(AT - 115), "to": iso(AT + 7)})
        self.assertEqual(status, 200, data)
        points = data["results"][0]["series"]["__all__"]
        self.assertEqual(points[-1], dict(timestamp=iso((AT + 7) // 60 * 60), value=6))

    def test_widget_errors(self):
        status, data = self.widget(dict(type="logql", query='sum(count_over_time(%s[1m]))' % S),
                                   **{"from": iso(AT - 31 * 86400)})
        self.assertEqual((status, data["error"]), (422, "LogQL: the query range exceeds 721 hours"))
        status, data = self.widget(dict(type="logql", query=S))
        self.assertEqual(status, 422)
        self.assertTrue(data["error"].startswith("LogQL: a widget charts numbers"), data)
        status, data = self.widget(dict(type="logql", query='sum(count_over_time(%s | json [1m]))' % S))
        self.assertEqual(status, 422)
        self.assertTrue(data["error"].startswith("LogQL: pipeline error: 'JSONParserErr'"), data)

    def test_parse_checks(self):
        for query, message in [
            ('avg_over_time(%s[5m])' % S, "avg_over_time needs an unwrapped value"),
            ('count_over_time(%s | unwrap a [5m])' % S, "count_over_time counts lines and cannot take an unwrapped value"),
            ('quantile_over_time(1.5,%s | unwrap a [5m])' % S, "the quantile must be between 0 and 1"),
            ('count_over_time(%s [700h] offset 30h)' % S, "exceed the limit"),
            # Wrapped to 64 bits of milliseconds, the first is 384 ms and the second has no absolute value.
            ('count_over_time(%s [5m] offset 18446744073709552)' % S, "invalid offset"),
            ('count_over_time(%s [5m] offset 1152921504606846976)' % S, "invalid offset"),
            ('count_over_time(%s [1e999])' % S, ""),
            ('sum(__logql_0__)', "reserved selector name"),
            ('count_over_time(%s [5m]) by (region)' % S, "grouping is only allowed"),
            ('rate_counter(%s | unwrap a [5m])' % S, "rate_counter is not supported"),
        ]:
            with self.subTest(query=query):
                status, data = self.request("query", query=query, time=AT + 5)
                self.assertEqual(status, 400)
                self.assertIn(message, data)

    def test_range_limits_and_default_step(self):
        q = 'sum(count_over_time(%s[5m]))' % S
        status, _ = self.request("query_range", query=q, start=AT - 30 * 86400, end=AT, step=86400)
        self.assertEqual(status, 200)
        status, data = self.request("query_range", query=q, start=AT - 31 * 86400, end=AT, step=86400)
        self.assertEqual(status, 400)
        self.assertIn("query length: 744h0m0s, limit: 721h0m0s", data)
        values = self.metric("query_range", 'sum(count_over_time(%s[1h]))' % S, start=AT + 100 - 3601, end=AT + 100)["result"][0]["values"]
        self.assertEqual({b[0] - a[0] for a, b in zip(values, values[1:])}, {14})

    def test_execution_errors_are_bad_requests(self):
        status, data = self.request("query", query='sum(count_over_time(%s | json [1m]))' % S, time=AT + 5)
        self.assertEqual(status, 400)
        self.assertTrue(data.startswith("pipeline error: 'JSONParserErr'"), data)
        self.assertIn("Use a label filter to skip this error", data)
        status, data = self.request("query_range", query=ALL + ' |= "x"', start=AT - 90000, end=AT + 10)
        self.assertEqual(status, 400)
        self.assertIn("body search over more than 24 hours", data)
        status, _ = self.request("query_range", query=S + ' |= "x"', start=AT - 90000, end=AT + 10)
        self.assertEqual(status, 200)
        status, data = self.request("query_range", query='sum(count_over_time(%s |= "x" [25h]))' % ALL,
                                    start=AT, end=AT + 10, step=5)
        self.assertEqual(status, 400)

    def test_patterns(self):
        def bodies(stage):
            return sorted(v[1] for row in self.lines(f"{S} {stage}") for v in row["values"])
        self.assertEqual(bodies('|> "<_> 1"'), ["Order 1"])
        self.assertEqual(bodies('|> "<_>der<_>"'), ["Order 0", "Order 1", "Order 2"])
        self.assertEqual(bodies('|> "der"'), [])
        self.assertEqual(bodies('|> "Order <n>"'), ["Order 0", "Order 1", "Order 2"])
        self.assertEqual(len(bodies('!> "Order <_>"')), 3)
        rows = self.lines(S + ' |= "Order 2" | pattern "<kind> <_>: <rest>"')
        self.assertEqual([r["stream"]["kind"] for r in rows], ["Order"])
        [row] = self.lines(S + ' |= "a=1" | pattern "a=<first> b=<_> d=<second>"')
        self.assertEqual((row["stream"]["first"], row["stream"].get("second")), ("1", None))

    def test_a_template_fails_only_its_line(self):
        rows = self.lines(S + ' |~ "Order 0|a=1" | line_format `{{ count (replace "a=1" "[" __line__) "x" }}`')
        self.assertEqual({(v[1], r["stream"].get("__error__")) for r in rows for v in r["values"]},
                         {("0", None), ('a=1 b= c="q"', "TemplateFormatErr")})
        rows = self.lines(S + ' |= "Order 1" | line_format `{{ b64dec __line__ }}`')
        self.assertEqual(rows[0]["values"][0][1], "illegal base64 data at input byte 5")

    def test_re2_patterns(self):
        for pattern, lines in [('{"a', 2), ('"b":{', 1), ("Order [0[]", 1), (r'\Q{"a.b"\E', 1), (r"\117rder", 3), ("O{1,}rder", 3), ("O{,1}", 0)]:
            with self.subTest(pattern=pattern):
                rows = self.lines(f"{S} |~ {json.dumps(pattern)}")
                self.assertEqual(sum(len(r["values"]) for r in rows), lines)
        [row] = self.lines(S + ' | regexp `{"a":"(?P<first>[^"]+)` | first="1"')
        self.assertEqual(row["values"][0][1], '{"a":"1","b":{"c":2},"d":""}')
        status, text = self.request("query_range", query=S + ' |~ "(a"', start=AT - 60, end=AT + 60)
        self.assertEqual((status, "invalid regular expression \"(a\"" in text), (400, True), text)

    def test_extreme_times(self):
        low, high = -2**63 + 1, 2**63 - 1
        for start, end in [(low, high), (0, high)]:
            status, text = self.request("query_range", query=S, start=start, end=end)
            self.assertEqual((status, "exceeds the limit" in text), (400, True), text)
            self.assertEqual(self.request("labels", start=start, end=end)[1]["data"], [])
        status, text = self.request("query", query=f"count_over_time({S}[1m])", time=low)
        self.assertEqual((status, text), (400, "the log window is outside the nanosecond timestamp range"))
        for window in ["[106752d]", "[1h] offset 106752d", "[106751d]", "[400d] offset 400d"]:
            with self.subTest(window=window):
                self.assertEqual(self.request("query", query=f"count_over_time({S}{window})", time=AT)[0], 400)

    def test_label_kinds(self):
        row, = self.lines(S + ' |= "{\\"a\\":"')
        self.assertEqual(row["stream"]["__error___extracted"], "x")
        self.assertEqual(row["stream"]["trace_id"], "tt")
        self.assertNotIn("__error__", row["stream"])
        row, = self.lines(S + ' |= "{\\"a\\":" | json')
        self.assertEqual((row["stream"]["a"], row["stream"]["b_c"]), ("1", "2"))
        self.assertNotIn("d", row["stream"])
        for stages in (' |= "a=1" | logfmt | logfmt', ' |= "a=1" | logfmt --keep-empty'):
            row, = self.lines(S + stages)
            self.assertEqual({k: row["stream"].get(k) for k in ("a", "b", "c", "a_extracted", "severity_number")},
                             dict(a="1", b=None, c="q", a_extracted=None, severity_number=None))
        row, = self.lines(S + ' |= "a.b" | json')
        self.assertEqual((row["stream"]["r__gion"], row["stream"]["a_b"]), ("W", "2"))
        self.assertNotIn("a_b_extracted", row["stream"])
        row, = self.lines(S + ' |= "Order 1" | label_format region="{{.region}}x", lvl=detected_level', CATEGORIZE)
        self.assertEqual(row["stream"], dict(region="Eastx", service_name="orders"))
        self.assertEqual(row["values"][0][2]["parsed"], dict(lvl="info"))
        self.assertNotIn("detected_level", row["values"][0][2]["structuredMetadata"])

    def test_metadata_sampling(self):
        status, data = self.request("detected_fields", query=S, start=AT - 1, end=AT + 10)
        self.assertEqual(status, 200)
        labels = [f["label"] for f in data["fields"]]
        for name in ("__error___extracted", "a", "a_b", "b_c", "c", "detected_level"):
            self.assertIn(name, labels)
        self.assertNotIn("service_name", labels)
        status, data = self.request("index/stats", query=ALL, start=AT - 1, end=AT + 10)
        self.assertEqual((status, data["streams"], data["entries"]), (200, 2, 7))
        status, data = self.request("label/severity_number/values", start=AT - 1, end=AT + 10)
        self.assertEqual(data["data"], ["9"])
        status, data = self.request("series", **{"match[]": ALL, "start": AT - 1, "end": AT + 10})
        self.assertEqual(data["data"], [dict(region="East", service_name="orders"), dict(service_name="pay")])
        status, data = self.request("labels", query="{}", start=AT - 1, end=AT + 10)
        self.assertEqual(status, 400)

    def test_log_query_times_interval_and_stats(self):
        values = [v[0] for row in self.lines(S, start=f"{AT + 2}.000000001") for v in row["values"]]
        self.assertNotIn(str((AT + 2) * 10**9), values)
        self.assertIn(str((AT + 3) * 10**9), values)
        values = sorted(v[0] for row in self.lines(S, interval="2s", direction="forward") for v in row["values"])
        self.assertEqual(values, [str((AT + i) * 10**9) for i in (0, 2, 4, 6)])
        status, data = self.request("query_range", query=S + ' |= "Order"', start=AT - 1, end=AT + 10)
        self.assertEqual(data["data"]["stats"]["summary"]["totalLinesProcessed"], 3)
        self.assertEqual(data["data"]["stats"]["summary"]["totalEntriesReturned"], 3)

    def test_metric_results(self):
        result = self.metric("query_range", 'sum by (detected_level, service_name) (count_over_time(%s[4s]))' % ALL,
                             start=AT, end=AT + 10, step=2)["result"]
        self.assertEqual([r["metric"] for r in result], sorted([r["metric"] for r in result], key=lambda m: sorted(m.items())))
        self.assertEqual(self.metric("query", "vector(1)", time=AT)["result"], [dict(metric={}, value=[AT, "1"])])
        self.assertEqual(self.metric("query", "1+1", time=AT)["result"], [AT, "2"])
        result = self.metric("query", 'sum(sum_over_time(%s |~ "Order|Pay" | regexp "(?P<n>[0-9]+)" | unwrap n | n > 1 [1m]))' % ALL,
                             time=AT + 6)["result"]
        self.assertEqual(result, [dict(metric={}, value=[AT + 6, "2"])])
        result = self.metric("query_range", 'sum(count_over_time(%s | json [1s]))' % S, start=AT + 3, end=AT + 6, step=3)["result"]
        self.assertEqual(result[0]["values"], [[AT + 3, "1"], [AT + 6, "1"]])


if __name__ == "__main__":
    unittest.main()
