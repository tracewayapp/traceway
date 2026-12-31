"""Issue grouping and retry behavior for OTLP log events."""
import os
import unittest
from server import fresh, logs, WINDOW, PAGE, TRACE

PATH = "exception-stack-traces"
ID = "09cb89ff-9ce4-4287-8fec-3e4deee44933"


def batch():
    data = logs(6)
    rows = data["resourceLogs"][0]["scopeLogs"][0]["logRecords"]
    for i, row in enumerate(rows):
        if i < 2:
            row["eventName"] = "exception"
            fields = {"exception.type": "Error", "exception.message": f"bad {i}",
                      "exception.stacktrace": f"    /dir{i}/main.js:42:{i+1}"}
            if i == 1:
                fields["traceway.exception.id"] = ID
        elif i < 5:
            fields = {"event.name": "traceway.message"}
            row["body"]["stringValue"] = ["Order 10000", "Order 20000", ""][i-2]
        else:
            continue
        row["attributes"] += [dict(key=k, value=dict(stringValue=v)) for k,v in fields.items()]
    return data


HASH = "404501f0ee340307"


class Issues(unittest.TestCase):
    def setUp(self):
        self.c = self.enterContext(fresh())
        self.c.register()
        self.send()

    def send(self):
        return self.c.call("POST", "otel/v1/logs", batch(), token=self.c.ingest)

    def query(self, path=PATH, status=200, **filters):
        return self.c.call("POST", path, {**PAGE, **WINDOW, **filters}, scoped=True, status=status)

    def test_grouping(self):
        rows = self.query()["data"]
        self.assertEqual([(r["exceptionHash"], r["count"]) for r in rows],
                         [(HASH, 2), ("3c7b263ff177dd3e", 1), ("bed8ab5edf2ed133", 1)])
        self.assertEqual(len(self.query(searchType="messages")["data"]), 2)
        self.assertEqual(len(self.query(searchType="issues")["data"]), 1)
        self.assertFalse(self.query(searchType="regex", search="Order.*")["data"])
        row = self.query(search="BAD 0")["data"][0]
        self.assertEqual(row["count"], 1)
        self.assertEqual(sum(p["count"] for p in row["hourlyTrend"]), 2)
        self.assertEqual(self.query(orderBy="last_seen")["data"][0]["stackTrace"], "Order 20000")

    @unittest.skipUnless("CLICKHOUSE_HTTP_URL" in os.getenv("TEST_DATABASES", ""), "counts ClickHouse statements")
    def test_a_page_reads_all_trends_at_once(self):
        from parity_metrics import clickhouse
        body = batch()
        record = body["resourceLogs"][0]["scopeLogs"][0]["logRecords"][0]
        names = ["".join(chr(97 + int(d)) for d in str(100 + i)) for i in range(30)]
        body["resourceLogs"][0]["scopeLogs"][0]["logRecords"] = [record | dict(eventName="exception", attributes=[
            dict(key=f"exception.{k}", value=dict(stringValue=v)) for k, v in
            dict(type=f"Error{n}", message="no", stacktrace=f"Error{n}: no\n    at {n} (/srv/{n}.js:3:1)").items()]) for n in names]
        self.c.call("POST", "otel/v1/logs", body, token=self.c.ingest)

        def statements():
            return int(clickhouse("SELECT sum(value) FROM system.events WHERE event='SelectQuery'"))
        page = self.query(pagination=dict(page=1, pageSize=50))
        self.assertGreater(len(page["data"]), 30)
        self.assertTrue(all(row["hourlyTrend"] for row in page["data"]))
        spent = []
        for _ in range(5):
            before = statements()
            self.query(pagination=dict(page=1, pageSize=50))
            spent.append(statements() - before)
        self.assertLess(min(spent), 8, spent)

    def test_span_event(self):
        import traces
        data = traces.batch()
        span = data["resourceSpans"][0]["scopeSpans"][0]["spans"][0]
        attrs = [dict(key="exception.type", value=dict(stringValue="MyError"))]
        span["attributes"] = span["attributes"] + attrs
        span["events"] = [dict(name="exception", timeUnixNano=span["startTimeUnixNano"],
                               attributes=attrs)]
        self.c.call("POST", "otel/v1/traces", data, token=self.c.ingest)
        group, = self.query(search="MyError")["data"]
        self.assertEqual(group["count"], 1)
        item, = self.query(PATH + "/" + group["exceptionHash"])["occurrences"]
        self.assertEqual(item["traceType"], "endpoint")
        self.assertEqual(item["spanId"], span["spanId"])

    def test_replay(self):
        self.send()
        detail = self.query(PATH + "/" + HASH)
        self.assertEqual(detail["group"]["count"], 4)
        occurrences = detail["occurrences"]
        self.assertEqual([r["id"] for r in occurrences[:2]], [ID, ID])
        self.assertEqual(occurrences[2]["id"], occurrences[3]["id"])
        item = self.query(PATH + "/by-id/" + ID)["exception"]
        self.assertEqual(item["traceId"], TRACE)
        self.assertEqual(item["attributes"], {"exception.type":"Error", "exception.message":"bad 1",
                                              "region":"South", "ms":"1"})
        self.assertEqual(item["stackTrace"], "Error: bad 1\n    /dir1/main.js:42:2")
        self.query(PATH + "/by-id/invalid", status=400)
        self.query(PATH + "/missing", status=404)

    def bench(self):
        from statistics import median
        from time import perf_counter_ns
        for fn in (self.send, self.query):
            samples = []
            for _ in range(55):
                start = perf_counter_ns()
                fn()
                samples.append((perf_counter_ns() - start) / 1000)
            print(fn.__name__, median(samples[5:]), sorted(samples[5:])[47])
        self.assertEqual(self.query()["data"][0]["count"], 112)


if __name__ == "__main__":
    import sys
    if "--bench" in sys.argv:
        Issues("bench").debug()
    else:
        unittest.main()
