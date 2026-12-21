"""The answers of the Prometheus and Loki query APIs that ROUTE_CHECKS.md lists, as Go main gives them."""
from contextlib import closing
from http.client import HTTPConnection
import time
import unittest
from urllib.parse import urlencode

from checks import Checks
from parity_promql import RESOURCE, gauge, point
from server import AT, logs

FORM = {"Content-Type": "application/x-www-form-urlencoded"}
LONG = "a" * (16 << 10)
OVER = b"query=" + b"a" * (8 << 20)
RANGE = dict(start=AT, end=AT + 60, step=15)
MATCH = "match[]"
# One nanosecond: the deadline has passed before the query starts.
EXPIRED = "0.000000001"
SELECT = '{service_name="orders"}'
COUNT = f"count_over_time({SELECT}[5m])"
WIDE = '{service_name="' + LONG + '"}'


class Api(Checks):
    api = ""

    def setUp(self):
        super().setUp()
        self.api = self.api.format(self.c.project)

    def get(self, path, status, q=(), **more):
        q = q if isinstance(q, str) else urlencode({**dict(q), **more}, doseq=True)
        return self.ask("GET", f"{self.api}{path}?{q}", status=status)

    def post(self, path, status, q=(), **more):
        q = q if isinstance(q, str) else urlencode({**dict(q), **more}, doseq=True)
        return self.ask("POST", self.api + path, q.encode(), status=status, headers=FORM)

    def both(self, path, status, q=(), **more):
        return self.get(path, status, q, **more), self.post(path, status, q, **more)

    def over(self, method, path, status, q=()):
        """Send a form body over the 8 MB cap on a connection of its own, since the server closes it."""
        with closing(HTTPConnection("127.0.0.1", self.c.conn.port, timeout=30)) as conn:
            conn.putrequest(method, f"/api/{self.api}{path}?{urlencode(q)}")
            for name, value in {**FORM, "Authorization": "Bearer " + self.c.token,
                                "Content-Length": str(len(OVER))}.items():
                conn.putheader(name, value)
            conn.endheaders()
            try:
                conn.send(OVER)
            except OSError:
                pass
            reply = conn.getresponse()
            raw = reply.read()
        if reply.status != status:
            self.wrong.append(f"{method} {path} with a body over 8 MB: expected {status}, got {reply.status} {raw[:200]!r}")


class Prometheus(Api):
    api = "prometheus/{}/api/v1/"

    def store(self, *metrics, registered):
        body = dict(resourceMetrics=[dict(resource=RESOURCE, scopeMetrics=[dict(metrics=list(metrics))])])
        self.c.call("POST", "otel/v1/metrics", body, token=self.c.ingest)
        for _ in range(100):
            if len(self.c.call("GET", self.api + "metadata")["data"]) >= registered:
                break
            time.sleep(.1)

    def evaluation(self, path, **at):
        """The answers the instant and the range query share."""
        for bad in [dict(query=""), dict(query=" "), dict(query="temp{"), dict(query=LONG + "a"),
                    dict(limit=-1), dict(limit="x"), dict(lookback_delta="x"), dict(lookback_delta=-1),
                    dict(timeout="x"), dict(timeout=0), dict(timeout=-1)]:
            self.both(path, 400, {"query": "temp", **at, **bad})
        self.both(path, 400, "query=%zz")
        self.both(path, 503, query="temp", timeout=EXPIRED, **at)
        self.over("POST", path, 413)

    def test_query(self):
        self.both("query", 400, query="temp", time="x")
        self.evaluation("query", time=AT)

    def test_query_range(self):
        for bad in [dict(start=""), dict(start="x"), dict(end=""), dict(end="x"), dict(end=AT - 1),
                    dict(start=0), dict(step=""), dict(step="x"), dict(step=0), dict(step=-5),
                    dict(step="0.0001"), dict(start=AT - 20000, step=1)]:
            self.both("query_range", 400, {"query": "temp", **RANGE, **bad})
        for missing in RANGE:
            self.both("query_range", 400, {k: v for k, v in RANGE.items() if k != missing}, query="temp")
        self.both("query_range", 400, RANGE, query="temp[5m]")
        self.evaluation("query_range", **RANGE)

    def test_limits(self):
        rooms = [point(AT, 1, room="A"), point(AT, 2, room="B")]
        self.store(gauge("temp", rooms), *[gauge(f"filler.{i}", rooms[:1]) for i in range(200)], registered=201)
        for path, at in ("query", dict(time=AT + 2)), ("query_range", RANGE):
            self.both(path, 422, at, query='{room="A"}')
            self.both(path, 422, at, query="temp + on() temp")
            self.both(path, 200, at, query="temp")
        for path in "series", "labels", "label/room/values":
            self.get(path, 200, {MATCH: '{room="A"}'})

    def test_series(self):
        for path in "series", "labels", "label/room/values":
            for bad in [dict(start="x"), dict(end="x"), dict(start="x", end="y"), dict(start=AT, end=AT - 1),
                        {MATCH: ["temp"] * 101}, {MATCH: "temp{"}, {MATCH: '{a="' + LONG + '"}'},
                        dict(limit=-1), dict(limit="x")]:
                self.get(path, 400, {MATCH: "temp", **bad})
                if not path.startswith("label/"):
                    self.post(path, 400, {MATCH: "temp", **bad})
            self.get(path, 400, "match[]=%zz")
            self.get(path, 200, {MATCH: "{}"})
        self.both("series", 400)
        self.post("series", 400, "match[]=%zz")
        self.over("POST", "series", 413)
        self.over("POST", "labels", 413)

    def test_metadata(self):
        for bad in "limit=-1", "limit=x", "metric=%zz":
            self.get("metadata", 400, bad)

    def test_get_ignores_the_body(self):
        for path, q in [("query", dict(query="temp")), ("query_range", dict(RANGE, query="temp")),
                        ("series", {MATCH: "temp"}), ("labels", {}), ("format_query", dict(query="temp")),
                        ("label/room/values", {}), ("metadata", {})]:
            self.over("GET", path, 200, q)

    def test_format_query(self):
        for bad in "query=", "query=temp{", "query=" + LONG + "a", "query=%zz":
            self.both("format_query", 400, bad)
        self.over("POST", "format_query", 413)


class Loki(Api):
    api = "loki/{}/loki/api/v1/"

    def setUp(self):
        super().setUp()
        self.c.call("POST", "otel/v1/logs", logs(3), token=self.c.ingest)

    def test_query(self):
        for bad in [dict(), dict(query=""), dict(query=SELECT), dict(query="{"), dict(query="{}"),
                    dict(query='{service_name=~".*"}'), dict(query="temp"), dict(query=WIDE),
                    dict(query=COUNT, time="x"), dict(query=COUNT, time="1.5x"), dict(query=COUNT, time="9" * 23)]:
            self.both("query", 400, bad)
        self.both("query", 400, "query=%zz")
        self.over("POST", "query", 413)

    def test_query_range(self):
        at = dict(start=AT, end=AT)
        for bad in [dict(at, query=""), dict(at, query="{"), dict(at, query=WIDE), dict(at, query="temp"),
                    dict(at, query=SELECT + ' | json | line_format "{{"'),
                    dict(start="x"), dict(start="1.5x"), dict(start="9" * 23), dict(start=1), dict(end="x"),
                    dict(since="x"), dict(since="-5m"), dict(start=2000000000, end=1700000000),
                    dict(at, limit=0), dict(at, limit="x"), dict(at, limit=5001), dict(at, direction="up"),
                    dict(at, interval="x"), dict(at, interval=-1),
                    dict(at, query=COUNT, step="x"), dict(at, query=COUNT, step=0), dict(at, query=COUNT, step=-1),
                    dict(at, query=COUNT, step="0.0001"),
                    dict(query=COUNT, start=1790000000, end=1790100000, step=1),
                    dict(query='{service_name=~".+"} |= "x"', start=1797000000, end=1797200000)]:
            self.both("query_range", 400, {"query": SELECT, **bad})
        self.both("query_range", 400, "query=%zz")
        self.over("POST", "query_range", 413)

    def test_metadata(self):
        for path, name in [("series", MATCH), ("labels", "query"), ("index/stats", "query"), ("label", "query"),
                           ("label/service_name/values", "query"), ("detected_fields", "query")]:
            ask = self.both if path in ("series", "labels", "index/stats") else self.get
            for bad in [dict(start="x"), dict(end="x"), dict(since="x"), dict(start=2000000000, end=1700000000),
                        {name: "{"}, {name: "{}"}, {name: SELECT + ' |= "x"'}, {name: WIDE}, {name: [SELECT] * 17}]:
                ask(path, 400, {name: SELECT, **bad})
            ask(path, 400, name + "=%zz")
            ask(path, 200)
        self.both("series", 400, {MATCH: [SELECT] * 9, "match": [SELECT] * 8})
        self.both("series", 400, match="{")
        for path in "series", "labels", "index/stats":
            self.over("POST", path, 413)

    def test_get_ignores_the_body(self):
        self.over("GET", "query", 200, dict(query=COUNT))
        for path in "query_range", "series", "labels", "index/stats", "label", "label/service_name/values", "detected_fields":
            self.over("GET", path, 200, dict(query=SELECT))


if __name__ == "__main__":
    unittest.main()
