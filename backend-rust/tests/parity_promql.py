"""PromQL reads, label naming, widget limits and metric query rate edges, as Go main answers them."""
import time
import unittest
from urllib.parse import urlencode

from server import AT, CLICKHOUSE, fresh, iso, logs

RESOURCE = logs(1)["resourceLogs"][0]["resource"]
MINUTE = AT // 60 * 60 - 300


def point(t, value, **tags):
    return dict(timeUnixNano=str(int(t * 10**9)), asDouble=value,
                attributes=[dict(key=k, value=dict(stringValue=v)) for k, v in tags.items()])


def gauge(name, points):
    return dict(name=name, unit="1", gauge=dict(dataPoints=points))


def counter(name, points):
    return dict(name=name, unit="1", sum=dict(isMonotonic=True, aggregationTemporality=2, dataPoints=points))


class Parity(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.c = c = cls.enterClassContext(fresh())
        c.register()
        metrics = [
            gauge("temp", [point(AT + i, i, room="A") for i in range(3)]),
            gauge("dup", [point(AT, 10, **{"host.name": "a"}), point(AT + 2, 30, **{"host.name": "a"}),
                          point(AT + 1, 20, host_name="a"), point(AT + 2, 50, host_name="a")]),
            counter("hits", [point(AT, 5, **{"host.name": "a"}), point(AT + 2, 8, **{"host.name": "a"}),
                             point(AT + 1, 10, host_name="a"), point(AT + 2, 12, host_name="a")]),
            gauge("lat", [point(MINUTE + s, v) for s, v in
                          [(1, 1), (2, 5), (3, 3), (61, 2), (62, 8), (63, 4)]]),
            gauge("many", [point(AT, i, i=str(i)) for i in range(201)]),
            counter("resets", [point(MINUTE + 1, 10), point(MINUTE + 61, 20), point(MINUTE + 121, 2)]),
            gauge("rooms", [point(AT, 1, room="A", x="1"), point(AT, 2, room="A", x="2")]),
            gauge("one", [point(AT, 5, room="A", owner="z")]),
            counter("reqs", [point(AT - 240 + i * 60, i * 10, room="A") for i in range(5)]),
            gauge("hosted", [point(AT, 1, **{"host.name": "h1"}), point(AT, 2, **{"host.name": "h2"})]),
        ]
        metrics += [gauge(f"filler.{i}", [point(AT, i, room="A")]) for i in range(200)]
        body = dict(resourceMetrics=[dict(resource=RESOURCE, scopeMetrics=[dict(metrics=metrics)])])
        c.call("POST", "otel/v1/metrics", body, token=c.ingest)
        cls.api = f"prometheus/{c.project}/api/v1/"
        for _ in range(100):
            if len(c.call("GET", cls.api + "metadata")["data"]) >= 210:
                break
            time.sleep(.1)

    def prom(self, path, status=200, **q):
        return self.c.call("GET", self.api + path + "?" + urlencode(q, doseq=True), status=status)

    def values(self, expr, start, end, step):
        data = self.prom("query_range", query=expr, start=start, end=end, step=step)["data"]["result"]
        return [(r["metric"], [float(v) for _, v in r["values"]]) for r in data]

    def widget(self, query, status=200, minutes=1, start=AT - 3600, end=AT + 3, whole=False):
        body = dict(queries=[dict(type="promql", query=query)], **{"from": iso(start), "to": iso(end)},
                    intervalMinutes=minutes, wholeRange=whole)
        return self.c.call("POST", "metrics/query", body, scoped=True, status=status)

    def test_selector_limits(self):
        reply = self.prom("query", 422, query='{room="A"}', time=AT + 2)
        self.assertEqual(reply["errorType"], "execution")
        self.assertIn("matches 210 metrics; select at most 200", reply["error"])
        rows = self.prom("query", query="temp", time=AT + 2)["data"]["result"]
        self.assertEqual([r["value"][1] for r in rows], ["2"])

    def test_duplicate_series(self):
        self.assertEqual(self.values('dup{host_name="a"}', AT, AT + 3, 1),
                         [({"__name__": "dup", "host_name": "a", "server_name": "orders"}, [10, 20, 40, 40])])
        self.assertEqual(self.values('hits{host_name="a"}', AT, AT + 3, 1),
                         [({"__name__": "hits", "host_name": "a", "server_name": "orders"}, [5, 15, 20, 20])])

    def test_rollup_extremes(self):
        end = MINUTE + 240
        cases = [("max_over_time((-lat)[5m:1m])", -1), ("-max_over_time((-lat)[5m:1m])", 1),
                 ("max_over_time(abs(lat)[5m:1m])", 14 / 3), ("max_over_time(lat[5m:1m])", 8),
                 ("min_over_time(sum(lat)[5m:1m])", 3)]
        for expr, want in cases:
            with self.subTest(expr=expr):
                [(_, got)] = self.values(expr, end, end, 60)
                self.assertAlmostEqual(got[0], want)

    def test_variables(self):
        for query, status in [('label_replace(temp, "to", "$1", "room", "(.*)")', 200),
                              ('label_replace(temp{room="$room"}, "to", "$1", "room", "(.*)")', 422),
                              ('label_replace(temp, "$to", "$1", "room", "(.*)")', 422),
                              ("vector($__range_ms_x)", 422), ("vector($__interval_s)", 422)]:
            with self.subTest(query=query):
                self.widget(query, status)
        series = self.widget("vector($__rate_interval_ms)", minutes=5)["results"][0]["series"]
        self.assertEqual({p["value"] for p in series["__all__"]}, {360000})
        series = self.widget("count_over_time(vector(1)[$__range:100ms])", end=AT, start=AT - 90.5,
                             whole=True)["results"][0]["series"]
        self.assertEqual(series["__all__"][0]["value"], 905)

    def test_grouped_matches_must_stay_unique(self):
        def rows(query, status=200):
            reply = self.prom("query", status, query=query, time=AT + 2)
            return reply["error"] if status != 200 else sorted(r["value"][1] for r in reply["data"]["result"])
        self.assertEqual(rows("rooms * on(room) group_left(owner) one"), ["10", "5"])
        two = '{__name__=~"temp|reqs", room="A"}'
        self.assertEqual(rows(f"{two} > on(room) group_left() one"), ["40"])
        for query in [f"{two} * on(room) group_left() one", f"one * on(room) group_right() {two}",
                      "rooms * on(room) group_left(x) one"]:
            with self.subTest(query=query):
                self.assertIn("grouping labels must ensure unique matches", rows(query, 422))

    def test_modifiers(self):
        [(_, whole)] = self.values("max_over_time((reqs @ start())[2m:1m])", AT - 120, AT, 60)
        self.assertEqual(whole, [10, 10, 10])
        [(_, whole)] = self.values("max_over_time((reqs @ end())[2m:1m])", AT - 120, AT, 60)
        self.assertEqual(whole, [30, 30, 30])
        for query, want in [(f"rate(reqs[2m] @ {AT} smoothed)", 1 / 6), (f"increase(reqs[2m] smoothed @ {AT})", 20),
                            ("increase(reqs[2m] @ end() offset 1m smoothed)", 20), ("increase(reqs[2m]offset 1m anchored)", 20)]:
            with self.subTest(query=query):
                [row] = self.prom("query", query=query, time=AT)["data"]["result"]
                self.assertAlmostEqual(float(row["value"][1]), want)

    def test_groups_without_the_tag(self):
        # The embedded stores tell a missing tag from an empty one, ClickHouse does not.
        missing = "(empty)" if CLICKHOUSE else "__all__"
        for tag, want in (("nosuch", {missing}), ("host_name", {missing, "a"})):
            for aggregation in ("avg", "rate"):
                with self.subTest(tag=tag, aggregation=aggregation):
                    body = dict(queries=[dict(name="dup", aggregation=aggregation, groupBy=tag)], intervalMinutes=1,
                                **{"from": iso(AT - 3600), "to": iso(AT + 60)})
                    series = self.c.call("POST", "metrics/query", body, scoped=True)["results"][0]["series"]
                    self.assertEqual(set(series), want)

    def test_grafana_label_names(self):
        for name in ("host.name", "host_name", "U__host_2e_name"):
            with self.subTest(name=name):
                found = self.prom(f"label/{name}/values", **{"match[]": "hosted", "start": AT - 60, "end": AT + 60})
                self.assertEqual(found["data"], ["h1", "h2"])

    def test_range_series_are_sorted(self):
        rows = self.values('{__name__=~"many|rooms|temp"}', AT, AT + 60, 30)
        names = [sorted(metric.items()) for metric, _ in rows]
        self.assertGreater(len(names), 200)
        self.assertEqual(names, sorted(names))

    def test_widgets_name_the_language(self):
        for query, want in [(" ", "a PromQL source needs a query"), ("sum(", "PromQL: 1:5: parse error: unclosed left parenthesis"),
                            ("up{job=\"$job\"}", "PromQL: $job is not a variable a dashboard has; use $__interval, $__rate_interval or $__range")]:
            with self.subTest(query=query):
                body = dict(name="Bad", definition=dict(widgets=[dict(
                    title="t", widgetType="line_chart", config=dict(sources=[dict(type="promql", query=query)]))]))
                self.assertEqual(self.c.call("POST", "dashboards", body, scoped=True, status=422)["error"], want)

    def test_widgets_need_numbers(self):
        for query, problem in [("(temp[5m])", "a range vector"), ("((temp[5m:1m]))", "a range vector"), ('("x")', "a string")]:
            with self.subTest(query=query):
                self.assertIn(f"PromQL: the query returns {problem}; a widget needs a number per series", self.widget(query, 422)["error"])
                body = dict(name="Bad", widgets=[dict(title="t", widgetType="line_chart", config=dict(sources=[dict(type="promql", query=query)]))])
                board = self.c.call("POST", "dashboards", dict(name=query), scoped=True, status=201)["id"]
                reply = self.c.call("POST", f"dashboards/{board}/widgets", body["widgets"][0], scoped=True, status=422)
                self.assertIn(problem, reply["error"])

    def test_label_naming(self):
        self.assertEqual(self.prom("label/host_name/values", **{"match[]": "hosted"})["data"], ["h1", "h2"])
        self.assertEqual(self.prom("label/host_name/values")["data"], ["a", "h1", "h2"])
        rows = self.prom("series", **{"match[]": 'hosted{host_name="h1"}'}, start=AT - 60, end=AT + 60)["data"]
        self.assertEqual(rows, [{"__name__": "hosted", "host_name": "h1", "server_name": "orders"}])
        rows = self.prom("query", query="sum by (host_name) (hosted)", time=AT + 2)["data"]["result"]
        self.assertEqual(sorted(((r["metric"], r["value"][1]) for r in rows), key=lambda r: r[1]),
                         [({"host_name": "h1"}, "1"), ({"host_name": "h2"}, "2")])

    def test_widget_groups(self):
        result = self.widget("many", whole=True)["results"][0]
        self.assertEqual(len(result["series"]), 200)
        self.assertTrue(result["truncatedGroups"])
        self.assertNotIn("truncatedGroups", self.widget("temp", whole=True)["results"][0])

    def test_rate_reset(self):
        body = dict(queries=[dict(name="resets", aggregation="rate")], intervalMinutes=1,
                    **{"from": iso(MINUTE), "to": iso(MINUTE + 179)})
        series = self.c.call("POST", "metrics/query", body, scoped=True)["results"][0]["series"]["__all__"]
        self.assertEqual([(p["timestamp"], p["value"]) for p in series],
                         [(iso(MINUTE + 60), 10 / 60), (iso(MINUTE + 120), 0)])

    def test_long_ranges(self):
        window = {"from": iso(MINUTE - 7 * 3600), "to": iso(MINUTE + 300)}
        for name, agg, want in [("lat", "avg", 23 / 6), ("lat", "max", 8), ("lat", "min", 1), ("lat", "sum", 23),
                                ("lat", "count", 6), ("resets", "rate", 10 / (7 * 3600 + 300))]:
            with self.subTest(agg=agg):
                body = dict(queries=[dict(name=name, aggregation=agg)], wholeRange=True, **window)
                [point] = self.c.call("POST", "metrics/query", body, scoped=True)["results"][0]["series"]["__all__"]
                self.assertAlmostEqual(point["value"], want)
        body = dict(queries=[dict(name="resets", aggregation="rate")], intervalMinutes=1, **window)
        series = self.c.call("POST", "metrics/query", body, scoped=True)["results"][0]["series"]["__all__"]
        self.assertAlmostEqual(sum(p["value"] for p in series) * 60, 10)


class MetadataCut(unittest.TestCase):
    def test_cut(self):
        c = self.enterContext(fresh())
        c.register()
        api = f"prometheus/{c.project}/api/v1/"
        for chunk in range(11):
            rows = [point(AT, 1, i=str(chunk * 10000 + i)) for i in range(10000)]
            metrics = [gauge("bulk", rows)] + ([gauge("needle", [point(AT, 1, z="1")])] if chunk == 10 else [])
            body = dict(resourceMetrics=[dict(resource=RESOURCE, scopeMetrics=[dict(metrics=metrics)])])
            c.call("POST", "otel/v1/metrics", body, token=c.ingest)
        window = dict(start=AT - 60, end=AT + 60)
        for _ in range(100):
            if c.call("GET", api + "series?" + urlencode({"match[]": "needle", **window}))["data"]:
                break
            time.sleep(.1)
        rows = c.call("GET", api + "series?" + urlencode({"match[]": 'needle{z="1"}', **window}))["data"]
        self.assertEqual(rows, [{"__name__": "needle", "server_name": "orders", "z": "1"}])
        reply = c.call("GET", api + "label/z/values?" + urlencode({"match[]": '{z="1"}', **window}))
        self.assertEqual(reply["data"], ["1"])
        reply = c.call("GET", api + "labels?" + urlencode(window))
        self.assertEqual(reply["data"], ["__name__", "i", "server_name"])
        self.assertEqual(reply["warnings"], ["PromQL warning: more than 100000 series match; the answer covers the first 100000"])


if __name__ == "__main__":
    unittest.main()
