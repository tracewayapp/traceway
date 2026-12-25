"""Lists of endpoints, tasks and AI calls: what they sort, filter, count and chart."""
import unittest
from uuid import UUID

from server import AT, CLICKHOUSE, PAGE, WINDOW, fresh, iso


def report(*groups):
    """Traces of (name, duration in ms, status, count), a task when the name has no space."""
    rows = [(name, ms, status) for name, ms, status, count in groups for _ in range(count)]
    return dict(collectionFrames=[dict(traces=[
        dict(id=str(UUID(int=i + 1)), endpoint=name, isTask=" " not in name, recordedAt=iso(AT + i * .1), statusCode=status,
             bodySize=i, duration=int(ms * 10**6), attributes=dict(n=str(i)))
        for i, (name, ms, status) in enumerate(rows)])])


def call(i, minute, conversation, user, model, tool="", prompt="hi", cost=1.0, name="assistant"):
    fields = {"gen_ai.request.model": model, "gen_ai.system": "vendor", "gen_ai.operation.name": "chat",
              "gen_ai.conversation.id": conversation, "user.id": user, "gen_ai.usage.input_tokens": 10 * i,
              "gen_ai.usage.output_tokens": 1, "gen_ai.usage.total_cost": cost, "gen_ai.prompt": prompt,
              "gen_ai.completion": "".join(['{"content":[', ",".join('{"type":"tool_use","name":"%s"}' % t
                                            for t in tool.split()), "]}"])}
    kinds = {str: "stringValue", int: "intValue", float: "doubleValue"}
    start = (AT + minute) * 10**9
    return dict(traceId=f"{i:032x}", spanId=f"{i:016x}", kind=3, name=name, startTimeUnixNano=str(start),
                endTimeUnixNano=str(start + i * 10**7),
                attributes=[dict(key=k, value={kinds[type(v)]: v}) for k, v in fields.items()])


class Lists(unittest.TestCase):
    def setUp(self):
        self.c = self.enterContext(fresh())
        self.c.register()

    def post(self, path, **options):
        return self.c.call("POST", path, {**WINDOW, **PAGE, **options}, scoped=True)

    def names(self, path, **options):
        answer = self.post(path, **options)
        key = next(k for k in ("endpoint", "taskName", "traceName", "conversationId", "userId") if k in answer["data"][0])
        return [row[key] for row in answer["data"]]

    def test_groups(self):
        self.c.call("POST", "report", report(("GET /a", 900, 200, 4), ("GET /b", 100, 200, 3), ("POST /c", 10, 500, 1200),
            ("GET /d", 20, 200, 6), ("GET /e", 30, 200, 5), ("GET /f", 5, 200, 1), ("GET /g", 1, 200, 2),
            ("mail", 50, 200, 3), ("sweep", 5, 200, 9)), token=self.c.ingest)
        grouped = "endpoints/grouped"
        for token, order in [("count", ["POST /c", "GET /d", "GET /e", "GET /a", "GET /b", "GET /g", "GET /f"]),
                             ("p95_duration", ["GET /a", "GET /b", "GET /e", "GET /d", "POST /c", "GET /f", "GET /g"]),
                             ("last_seen", ["GET /g", "GET /f", "GET /e", "GET /d", "POST /c", "GET /b", "GET /a"])]:
            with self.subTest(token):
                self.assertEqual(self.names(grouped, orderBy=token), order)
                self.assertEqual(self.names(grouped, orderBy=token, sortDirection="asc"), order[::-1])
                page = self.post(grouped, orderBy=token, pagination=dict(page=2, pageSize=3))
                self.assertEqual([r["endpoint"] for r in page["data"]], order[3:6])
                self.assertEqual(page["pagination"]["total"], 7)
        # A camelCase name is no column of Go's: the list falls back to the impact.
        worst = self.names(grouped, orderBy="impact")
        self.assertEqual(worst[0], "POST /c")
        self.assertEqual(self.names(grouped, orderBy="p95Duration")[0], "POST /c")
        self.assertEqual(self.names(grouped, search="POST"), ["POST /c"])
        self.assertEqual(self.names("tasks/grouped", orderBy="count"), ["sweep", "mail"])
        self.assertEqual(self.names("tasks/grouped", orderBy="p95_duration"), ["mail", "sweep"])
        self.assertEqual(self.names("tasks/grouped", orderBy="count", sortDirection="asc"), ["mail", "sweep"])
        past = self.post(grouped, pagination=dict(page=9, pageSize=50))
        self.assertEqual((past["data"], past["pagination"]["total"]), ([], 7))
        home = self.c.call("GET", "dashboard/overview", scoped=True)["worstEndpoints"]
        self.assertEqual((home[0]["endpoint"], len(home)), ("POST /c", 7))

    def test_chart(self):
        self.c.call("POST", "report", report(*[(f"GET /{name}", ms, 200, 2) for name, ms in
            [("a", 80), ("b", 70), ("c", 60), ("d", 50), ("e", 40), ("f", 30), ("g", 10)]]), token=self.c.ingest)
        chart = self.post("endpoints/chart", metricType="total_time", intervalMinutes=1440)
        self.assertEqual(chart["endpoints"], ["GET /a", "GET /b", "GET /c", "GET /d", "GET /e", "Other"])
        other = [p["value"] for p in chart["series"] if p["endpoint"] == "Other"]
        self.assertEqual(sum(other), 80)
        # The search is over names, as on the list below the chart.
        self.assertEqual(self.post("endpoints/chart", metricType="total_time", intervalMinutes=1440, search="/G")["endpoints"],
                         ["GET /g"])

    def test_runs(self):
        self.c.call("POST", "report", report(("GET /a", 30, 200, 2), ("GET /a", 10, 500, 2), ("GET /a", 20, 409, 3)),
                    token=self.c.ingest)
        path = "endpoints/endpoint?endpoint=GET%20%2Fa"
        def column(key, **options):
            return [r[key] for r in self.post(path, **options)["data"]]
        self.assertEqual(column("duration", orderBy="duration"), [n * 10**6 for n in (30, 30, 20, 20, 20, 10, 10)])
        self.assertEqual(column("statusCode", orderBy="status_code", sortDirection="asc"), [200, 200, 409, 409, 409, 500, 500])
        # Anything else sorts by time.
        self.assertEqual(column("bodySize", orderBy="statusCode"), [6, 5, 4, 3, 2, 1, 0])
        page = self.post(path, orderBy="body_size", pagination=dict(page=2, pageSize=3))
        self.assertEqual([r["bodySize"] for r in page["data"]], [3, 2, 1])
        self.assertEqual(page["pagination"]["total"], 7)
        self.assertEqual(page["stats"]["count"], 7)
        one = self.post(path, attributeFilters=[dict(key="n", value="5")])
        self.assertEqual(([r["bodySize"] for r in one["data"]], one["pagination"]["total"]), ([5], 1))
        self.assertEqual(len(column("id", attributeFilters=[dict(key="n", value="5", exclude=True)])), 6)

    def test_ai(self):
        self.c.call("PUT", "projects", dict(name="Orders", framework="opentelemetry", aiFlaggedLanguages=[],
                                            aiFlaggedTerms=["refund"]), scoped=True)
        spans = [call(1, 0, "one", "ann", "small", "search buy"), call(2, 1, "one", "bob", "large"),
                 call(3, 2, "two", "bob", "small", prompt="refund me"), call(4, 3, "two", "bob", "small", "buy", cost=.5),
                 call(5, 4, "three", "cat", "large", "buy", cost=9.), call(6, 5, "three", "cat", "large", name="planner")]
        self.c.call("POST", "otel/v1/traces", dict(resourceSpans=[dict(scopeSpans=[dict(spans=spans)])]), token=self.c.ingest)
        grouped = "ai-conversations/grouped"
        def found(**options):
            return sorted(r["conversationId"] for r in self.post(grouped, **options)["data"] or [])
        # One turn has to meet every filter; the conversation still counts all of its turns.
        self.assertEqual(found(model="small", toolName="buy"), ["one", "two"])
        self.assertEqual(found(model="large", toolName="buy"), ["three"])
        self.assertEqual(found(userId="ann"), ["one"])
        self.assertEqual(found(userId="bob"), ["one", "two"])
        self.assertEqual(found(userId="ann", model="large"), [])
        self.assertEqual(found(toolName="bu"), [])
        self.assertEqual(found(search="REFUND"), ["two"])
        self.assertEqual(found(flaggedOnly=True), ["two"])
        one = self.post(grouped, model="small", userId="ann")
        self.assertEqual((one["data"][0]["turns"], one["data"][0]["models"]), (2, ["large", "small"]))
        self.assertEqual(one["thresholds"], dict(p95Cost=2, p95Turns=2))
        self.assertEqual(one["facets"], dict(models=["large", "small"], tools=["buy", "search"]))
        self.assertEqual(self.names(grouped, orderBy="total_cost"), ["three", "one", "two"])
        self.assertEqual(self.names(grouped, orderBy="total_cost", sortDirection="asc"), ["two", "one", "three"])
        self.assertEqual(self.names(grouped, orderBy="totalCost"), ["three", "two", "one"])
        page = self.post(grouped, orderBy="total_cost", pagination=dict(page=2, pageSize=2))
        self.assertEqual(([r["conversationId"] for r in page["data"]], page["pagination"]["total"]), (["two"], 3))
        self.assertEqual(self.post(grouped, search="nobody")["data"], [])
        self.assertEqual(self.names("ai-users/grouped", orderBy="total_calls"), ["bob", "cat", "ann"])
        bob = next(r for r in self.post("ai-users/grouped")["data"] if r["userId"] == "bob")
        self.assertEqual((bob["conversationCount"], bob["avgTurns"], bob["minTurns"], bob["medianTurns"]), (2, 1.5, 1, 1.5))
        self.assertEqual(self.names("ai-traces/grouped"), ["assistant", "planner"])
        calls = self.post("ai-traces/trace?traceName=assistant", orderBy="input_tokens", pagination=dict(page=1, pageSize=2))
        self.assertEqual([r["inputTokens"] for r in calls["data"]], [50, 40])
        self.assertEqual((calls["pagination"]["total"], calls["stats"]["count"], calls["stats"]["totalCost"]), (5, 5, 12.5))
        turns = self.post("ai-conversations/conversation", conversationId="one")
        self.assertEqual(turns["data"][0]["toolNames"], ["search", "buy"])
        self.assertEqual((turns["stats"]["userId"], turns["stats"]["toolCallCount"]), ("bob", 2))

    def test_payload_failure(self):
        """A prompt that cannot be stored costs the row its text, never the span."""
        self.c.conn.close()
        blocked = self.c.directory / "storage"
        blocked.mkdir(exist_ok=True)
        (blocked / "ai-traces").write_text("in the way")
        spans = [call(1, 0, "one", "ann", "small")]
        self.c.call("POST", "otel/v1/traces", dict(resourceSpans=[dict(scopeSpans=[dict(spans=spans)])]), token=self.c.ingest)
        row, = self.post("ai-traces/trace?traceName=assistant")["data"]
        turns = self.post("ai-conversations/conversation", conversationId="one")["data"]
        self.assertEqual((row["model"], [t["input"] for t in turns]), ("small", [""]))

    def test_partitions(self):
        """An export over more days than one ClickHouse insert takes is stored in several, up to 800 days."""
        spans = [dict(traceId=f"{i + 1:032x}", spanId=f"{i + 1:016x}", kind=1, name="step",
                      startTimeUnixNano=str((AT - i * 86400) * 10**9),
                      endTimeUnixNano=str((AT - i * 86400) * 10**9 + 10**6)) for i in range(810)]
        answer = self.c.call("POST", "otel/v1/traces", dict(resourceSpans=[dict(scopeSpans=[dict(spans=spans)])]),
                             token=self.c.ingest)
        recent = self.post("spans/search", fromDate=iso(AT - 20 * 86400 - 60))["pagination"]["total"]
        if CLICKHOUSE:  # the latest days are the ones past the last insert
            self.assertEqual(answer, dict(partialSuccess=dict(rejectedSpans="10", errorMessage="10 spans could not be stored")))
            self.assertEqual(recent, 11)
        else:
            self.assertEqual((answer, recent), ({}, 21))

    def test_pages_of_equal_rows(self):
        """Each request is on one page, also where the column says nothing about their order."""
        for part in range(4):
            self.c.call("POST", "report", dict(collectionFrames=[dict(traces=[dict(
                id=str(UUID(int=part*10_000+i+1)), endpoint="GET /same", statusCode=200, duration=10**6,
                recordedAt=iso(AT+(i % 7))) for i in range(3000)])]), token=self.c.ingest)
        seen = set()
        for page in range(1, 11):
            rows = self.post("endpoints/endpoint?endpoint=GET+%2Fsame", orderBy="status_code",
                             pagination=dict(page=page, pageSize=100))["data"]
            seen.update(row["id"] for row in rows)
        self.assertEqual(len(seen), 1000)


if __name__ == "__main__":
    unittest.main()
