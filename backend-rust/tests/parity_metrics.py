"""Distributions once they are stored by the hour, the alert rules and SLOs that read them, and the
limits of client metrics across a restart, as Go main answers them."""
from contextlib import closing
import json
import os
from pathlib import Path
import secrets
import sqlite3
import tempfile
import time
import unittest
from urllib.parse import urlencode
from urllib.request import Request, urlopen

import parity_notify
from progress import attributes
from server import CLICKHOUSE, iso, serve

NOW = int(time.time())


def clickhouse(sql):
    env = json.loads(os.environ["TEST_DATABASES"])
    url = env["CLICKHOUSE_HTTP_URL"] + "/?" + urlencode(dict(database=env["CLICKHOUSE_DATABASE"]))
    headers = {"X-ClickHouse-User": env["CLICKHOUSE_USERNAME"], "X-ClickHouse-Key": env["CLICKHOUSE_PASSWORD"]}
    with urlopen(Request(url, sql.encode(), headers), timeout=30) as r:
        return r.read().decode()


def spread(name, at, counts, **tags):
    """A delta distribution; `counts` maps a stored bucket (eight per doubling) to its observations."""
    first = min(counts)
    buckets = [str(counts.get(i, 0)) for i in range(first, max(counts) + 1)]
    value = {i: 2 ** ((i + .5) / 8) for i in counts}
    data = dict(timeUnixNano=str(int(at) * 10**9), attributes=attributes(tags), scale=3,
                count=str(sum(counts.values())), sum=sum(value[i] * n for i, n in counts.items()),
                min=min(value.values()), max=max(value.values()), positive=dict(offset=first, bucketCounts=buckets))
    return dict(name=name, unit="ms", exponentialHistogram=dict(aggregationTemporality=1, dataPoints=[data]))


def batch(*rows, **resource):
    return dict(resourceMetrics=[dict(resource=dict(attributes=attributes(resource)), scopeMetrics=[dict(metrics=rows)])])


class Restarts(unittest.TestCase):
    def setUp(self):
        self.home = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.key = secrets.token_hex(32)

    def server(self, **settings):
        return serve(os.environ["SERVER"], self.home, self.key, settings=settings)

    def again(self, old, c):
        c.token, c.project, c.ingest = old.token, old.project, old.ingest
        return c

    def until(self, read, done, seconds=20):
        deadline = time.time() + seconds
        while not done(value := read()) and time.time() < deadline:
            time.sleep(.2)
        return value


class Hourly(Restarts):
    def test_hourly_rows(self):
        """Two days back rows are hourly on the embedded stores; on ClickHouse a month's range reads the
        hourly table, and the minutes of ten days ago are gone."""
        hour, ago = (NOW // 3600 - 48) * 3600, (NOW // 3600 - 240) * 3600
        with self.server() as first:
            first.register()
            rows = [spread("latency", hour + 600, {8: 60}, route="pay"), spread("latency", ago + 600, {16: 30}, route="pay")]
            first.call("POST", "otel/v1/metrics", batch(*rows), token=first.ingest)

            def total(c):
                body = {"from": iso(ago), "to": iso(hour + 3600), "wholeRange": True,
                        "queries": [dict(name="latency", aggregation="count")]}
                return c.call("POST", "metrics/query", body, scoped=True)["results"][0]["series"]
            self.until(lambda: total(first), lambda s: s and s["__all__"][0]["value"] == 90)
        if CLICKHOUSE:
            clickhouse("TRUNCATE TABLE metric_histograms")
        with self.server() as c:
            self.again(first, c)

            def chart(start, end, minutes, agg="count", **q):
                body = {"from": iso(start), "to": iso(end), "intervalMinutes": minutes,
                        "queries": [dict(name="latency", aggregation=agg, **q)]}
                series = c.call("POST", "metrics/query", body, scoped=True)["results"][0]["series"]
                return {k: [(p["timestamp"], round(p["value"], 6)) for p in v] for k, v in series.items()}

            def days(agg="count", **q):
                return chart(hour - 28 * 86400, hour + 86400, 30, agg, **q)
            halves = [(iso(ago), 15), (iso(ago + 1800), 15), (iso(hour), 30), (iso(hour + 1800), 30)]
            self.assertEqual(self.until(days, lambda v: len(v.get("__all__", [])) == 4), {"__all__": halves})
            self.assertEqual(days(groupBy="route"), {"pay": halves})
            self.assertEqual([v for _, v in days("p50")["__all__"]], [4.177095] * 2 + [2.088548] * 2)

            def prom(query, at):
                args = urlencode(dict(query=query, time=at))
                rows = c.call("GET", f"prometheus/{c.project}/api/v1/query?{args}")["data"]["result"]
                return [(r["metric"], round(float(r["value"][1]), 6)) for r in rows]
            for query, want in [("histogram_count(increase(latency[7d]))", []),
                                ("histogram_count(increase(latency[14d]))", [({"route": "pay"}, 90.3125)]),
                                ("histogram_quantile(0.5, sum(increase(latency[14d])))", [({}, 2.088548)])]:
                with self.subTest(query=query):
                    self.assertEqual(prom(query, hour + 7200), want)

            slo = dict(name="Fast", windowDays=30, sliKind="metric", targetPercent=99, bucketMinutes=60,
                       sliConfig=dict(metricName="latency", aggregation="distribution", operator="lte", threshold=3))
            slo = c.call("POST", "slos", slo, scoped=True, status=201)

            def buckets():
                window = dict(fromDate=iso(hour - 20 * 86400), toDate=iso(hour + 86400), intervalMinutes=60)
                return c.call("POST", f"slos/{slo['id']}/series", window, scoped=True)["buckets"]
            # A slice this recent is read from the minutes, which are gone from ClickHouse above.
            want = [(iso(ago), 0, 30)] + [(iso(hour), 60, 60)] * (not CLICKHOUSE)
            seen = self.until(buckets, lambda b: len(b) == len(want))
            self.assertEqual([(b["bucket"], b["good"], b["total"]) for b in seen], want)


class Objectives(Restarts):
    def test_history_late_data_and_new_definitions(self):
        old = NOW - 5 * 86400

        def requests(at, status, n):
            return [dict(id=f"{secrets.token_hex(4)}-0000-4000-8000-{secrets.token_hex(6)}", endpoint="GET /", duration=10**7,
                         statusCode=status, recordedAt=iso(at + i), isTask=False) for i in range(n)]

        with self.server(SLO_POLL_SECONDS="5") as c:
            c.register()

            def report(rows):
                c.call("POST", "report", dict(collectionFrames=[dict(traces=rows)]), token=c.ingest)
            report(requests(old, 500, 3) + requests(NOW - 90000, 200, 4) + requests(NOW - 300, 200, 5))
            config = dict(name="API", windowDays=7, sliKind="endpoint", sliConfig=dict(good="availability"), targetPercent=90)
            slo = c.call("POST", "slos", config, scoped=True, status=201)

            def sums():
                window = dict(fromDate=iso(NOW - 7 * 86400), toDate=iso(NOW + 60), intervalMinutes=1440)
                rows = c.call("POST", f"slos/{slo['id']}/series", window, scoped=True)["buckets"]
                return sum(b["good"] for b in rows), sum(b["total"] for b in rows)
            self.assertEqual(self.until(sums, lambda v: v == (9, 12)), (9, 12))
            row = self.until(lambda: c.call("GET", f"slos/{slo['id']}", scoped=True)["slo"], lambda s: s["currentSli"] == 75)
            self.assertEqual((row["currentSli"], row["status"]), (75, "breached"))
            report(requests(NOW - 420, 200, 4))
            self.assertEqual(self.until(sums, lambda v: v == (13, 16)), (13, 16))
            c.call("PUT", f"slos/{slo['id']}", dict(config, sliConfig=dict(good="availability", endpoint="GET /x")), scoped=True)
            self.assertEqual(self.until(sums, lambda v: v == (0, 0)), (0, 0))


class Rules(parity_notify.Notify):
    def send(self, *rows, **resource):
        self.c.call("POST", "otel/v1/metrics", batch(*rows, **resource), token=self.c.ingest)

    def subjects(self, n):
        return sorted(self.received(25)["subject"] for _ in range(n))

    def test_distribution_thresholds(self):
        self.start(NOTIFICATION_POLL_SECONDS="5")
        channel = self.channel()["id"]
        at = time.time() - 300
        self.send(spread("few", at, {32: 9}), spread("enough", at, {32: 10}), spread("split", at, {8: 5, 32: 5}))
        self.until_stored("split")

        def rule(name, agg, op, value, **cfg):
            self.rule("metric_threshold", channel, metricName=name, aggregation=agg, operator=op, thresholdValue=value,
                      lookbackMinutes=30, **cfg)
        rule("few", "p75", "gt", 2)
        rule("few", "max", "gt", 2)
        rule("enough", "p75", "gt", 2)
        rule("split", "good_ratio", "lt", 60, goodThreshold=4)
        self.assertEqual(self.subjects(3), ["[Orders] Metric enough is 16.71 (threshold: gt 2.00)",
                                            "[Orders] Metric few is 16.71 (threshold: gt 2.00)",
                                            "[Orders] Metric split is 50.00 (threshold: lt 60.00)"])
        self.quiet(7)

    def until_stored(self, name):
        for _ in range(60):
            if name in {m["name"] for m in self.c.call("GET", "metrics/discover", scoped=True)["metrics"] or []}:
                return
            time.sleep(.2)
        self.fail(f"{name} was never stored")

    def test_a_release_regression_is_reported_once(self):
        home, key = Path(self.enterContext(tempfile.TemporaryDirectory())), secrets.token_hex(32)
        settings = dict(NOTIFICATION_POLL_SECONDS="5")
        tag = "service.version"
        with serve(os.environ["SERVER"], home, key, settings=settings) as self.c:
            self.c.register()
            old, new = NOW - 5 * 3600, NOW - 3600
            self.send(spread("load", old, {40: 300}, **{tag: "1.9"}), spread("load", new, {40: 300}, **{tag: "1.9"}),
                      spread("load", new, {48: 300}, **{tag: "1.10"}),
                      # Slower only because its few observations are spread wide.
                      spread("noisy", old, {40: 300}, **{tag: "1.9"}), spread("noisy", new, {24: 80, 40: 40, 44: 30}, **{tag: "1.9"}),
                      spread("noisy", new, {24: 72, 40: 38, 47: 40}, **{tag: "1.10"}))
            self.until_stored("noisy")
            channel = self.channel()["id"]
            for name in ["load", "noisy"]:
                self.rule("metric_release_regression", channel, metricName=name, lookbackMinutes=180)
            msg = self.received(25)
            self.assertEqual(msg["subject"], "[Orders] Release 1.10 regressed load by 100%")
            self.assertEqual(msg["severity"], "critical")
            self.assertTrue(msg["body"].startswith("Release 1.10 has a load p75 of 66.83, 100% worse than release 1.9 (33.42) over the last 3 hours."), msg["body"])
            self.quiet(8)
        with serve(os.environ["SERVER"], home, key, settings=settings):
            self.quiet(9)


# Only the helpers of Notify are wanted here, not its tests.
for name in [n for n in dir(parity_notify.Notify) if n.startswith("test_")]:
    setattr(Rules, name, None)


class Population(Restarts):
    def send(self, c, *rows, **resource):
        c.call("POST", "otel/v1/metrics", batch(*rows, **resource), token=c.ingest)

    def names(self, c):
        return {m["name"] for m in c.call("GET", "metrics/discover", scoped=True)["metrics"] or []}

    def test_caps_survive_a_restart(self):
        settings = dict(CLIENT_METRICS_FLUSH_SECONDS="1")
        at = NOW - 60
        with self.server(**settings) as first:
            first.register(framework="react")
            for i in range(50):
                self.send(first, spread(f"cart.size.{i:02}", at, {8: 1}, shelf="a"), **{"service.version": f"1.{i}"})
            self.assertEqual(len(self.until(lambda: self.names(first), lambda v: len(v) == 50)), 50)
            time.sleep(3)
        with self.server(**settings) as c:
            self.again(first, c)
            self.send(c, spread("cart.late", at, {8: 1}))
            self.send(c, spread("browser.web_vital.lcp", at, {80: 1}), **{"service.version": "2.0"})
            self.send(c, spread("browser.web_vital.fcp", at, {80: 1}), **{"service.version": "1.49"})
            seen = self.until(lambda: self.names(c), lambda v: "browser.web_vital.fcp" in v)
            self.assertNotIn("cart.late", seen)

            def versions(name):
                body = {"from": iso(at - 60), "to": iso(at + 60), "wholeRange": True,
                        "queries": [dict(name=name, aggregation="count", groupBy="service.version")]}
                return list(c.call("POST", "metrics/query", body, scoped=True)["results"][0]["series"])
            self.assertEqual((versions("browser.web_vital.lcp"), versions("browser.web_vital.fcp")), (["other"], ["1.49"]))

    def test_country_and_page(self):
        path = self.home / "country.mmdb"
        path.write_bytes(country_database({127: "de"}))
        settings = dict(CLIENT_METRICS_FLUSH_SECONDS="1", GEOIP_DB_PATH=str(path), GEOIP_COUNTRY_HEADER="X-Country")
        with self.server(**settings) as c:
            c.register(framework="react")
            fields = {"browser.web_vital.name": "LCP", "browser.web_vital.value": "500", "browser.web_vital.rating": "good",
                      "url.full": "https://example.test/café/a b?x=1"}
            event = dict(eventName="browser.web_vital", timeUnixNano=str((NOW - 60) * 10**9), attributes=attributes(fields))
            body = dict(resourceLogs=[dict(scopeLogs=[dict(logRecords=[event])])])
            for country in [{}, {"X-Country": "fr"}, {"X-Country": "??"}]:
                c.call("POST", "otel/v1/logs", body, token=c.ingest, headers=country)

            def read(key):
                q = {"from": iso(NOW - 120), "to": iso(NOW), "wholeRange": True,
                     "queries": [dict(name="browser.web_vital.lcp", aggregation="count", groupBy=key)]}
                series = c.call("POST", "metrics/query", q, scoped=True)["results"][0]["series"]
                return {k: v[0]["value"] for k, v in series.items()}
            self.assertEqual(self.until(lambda: read("country"), lambda v: sum(v.values()) == 3), {"DE": 2, "FR": 1})
            self.assertEqual(read("url.path"), {"/caf%C3%A9/:id": 3})


def country_database(networks):
    """The smallest MaxMind DB file with one /8 per country, as backend/app/geoip/geoip_test.go builds it."""
    def control(kind, size):
        return bytes([size, kind - 7]) if kind > 7 else bytes([kind << 5 | size])

    def text(s):
        return control(2, len(s)) + s.encode()

    def number(kind, n):
        raw = n.to_bytes(8, "big").lstrip(b"\0") or b"\0"
        return control(kind, len(raw)) + raw
    data, nodes = b"", [[None, None]]
    for first, code in networks.items():
        leaf = ("data", len(data))
        data += control(7, 1) + text("country") + control(7, 1) + text("iso_code") + text(code)
        at = 0
        for bit in range(7, -1, -1):
            side = first >> bit & 1
            if bit == 0:
                nodes[at][side] = leaf
            elif nodes[at][side] is None:
                nodes.append([None, None])
                nodes[at][side] = len(nodes) - 1
            at = nodes[at][side]
    tree = b""
    for pair in nodes:
        for to in pair:
            value = len(nodes) if to is None else len(nodes) + 16 + to[1] if isinstance(to, tuple) else to
            tree += value.to_bytes(3, "big")
    meta = {"binary_format_major_version": number(5, 2), "binary_format_minor_version": number(5, 0),
            "build_epoch": number(9, NOW), "database_type": text("Test-Country"), "description": control(7, 0),
            "ip_version": number(5, 4), "languages": control(11, 0), "node_count": number(6, len(nodes)),
            "record_size": number(5, 24)}
    return (tree + bytes(16) + data + b"\xab\xcd\xefMaxMind.com" + control(7, len(meta))
            + b"".join(text(k) + v for k, v in meta.items()))


if __name__ == "__main__":
    unittest.main()
