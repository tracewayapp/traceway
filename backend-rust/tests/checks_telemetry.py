"""Refusals of the trace, profile, log, session and issue reads: bodies that do not bind, ids and unknown rows."""
import unittest
from uuid import UUID

from checks import Checks, MISSING
from native import frame, ROOT, SESSION
from server import AT, PAGE, TRACE, WINDOW, iso

BROKEN = (b"", b"{", b"[]", b'{"fromDate":"yesterday"}', dict(WINDOW, fromDate=5))
PAGED = ({}, dict(WINDOW, pagination=dict(page=0, pageSize=50)),
         dict(WINDOW, pagination=dict(page=1, pageSize=101)), dict(WINDOW, pagination="first"))
# Every spelling of a UUID that Go's uuid.Parse reads.
SPELLINGS = (UUID(MISSING).hex, "urn:uuid:" + MISSING, "%7B" + MISSING + "%7D", MISSING.upper())
MONTH = dict(fromDate=iso(AT - 40 * 86400), toDate=iso(AT))
REVERSED = dict(fromDate=WINDOW["toDate"], toDate=WINDOW["fromDate"])


class Reads(Checks):
    def post(self, path, answer=200, /, **fields):
        return self.ask("POST", path, {**WINDOW, **PAGE, **fields}, status=answer, scoped=True)

    def refuse(self, path, *bodies, status=400):
        for body in bodies:
            self.ask("POST", path, body, status=status, scoped=True)

    def same(self, found, expected, read=lambda found: found):
        """Compare a 200 answer. `ask` returns nothing for a wrong status, which it has reported itself."""
        if found is not None:
            self.assertEqual(read(found), expected)

    def rows(self, path, name):
        """A detail route: an id that is no UUID, then every spelling of one that names nothing."""
        self.post(path + "/unknown", 400)
        self.post(path + "/" + MISSING[:-1], 400)
        for spelling in (MISSING, *SPELLINGS):
            self.post(path + "/" + spelling, 404, **{name: iso(AT)})

    def test_endpoints(self):
        for path in ("endpoints", "endpoints/grouped"):
            self.refuse(path, *BROKEN, *PAGED, dict(WINDOW, **PAGE, search=5))
        self.post("endpoints/grouped", 422, methodFilter="FETCH")
        self.refuse("endpoints/endpoint", dict(WINDOW, **PAGE), b"{")
        self.refuse("endpoints/endpoint?endpoint=GET%20%2Forders", *BROKEN, *PAGED)
        self.refuse("endpoints/chart", *BROKEN, dict(WINDOW, intervalMinutes="1"))
        self.post("endpoints/chart", 422, metricType="p95", intervalMinutes=1, methodFilter="FETCH")
        self.rows("endpoints", "recordedAt")

    def test_slow_endpoints(self):
        route = "endpoints/slow?endpoint=GET%20%2Forders"
        self.ask("GET", "endpoints/slow", status=400, scoped=True)
        self.same(self.ask("GET", route, status=200, scoped=True), dict(offsetMs=0, reason=""))
        self.refuse("endpoints/slow", b"", b"{", {}, dict(endpoint="", offsetMs=5), dict(endpoint=5),
                    dict(endpoint="GET /orders", offsetMs=-1), dict(endpoint="GET /orders", offsetMs=1.5),
                    dict(endpoint="GET /orders", offsetMs=2**32), dict(endpoint="GET /orders", reason=[]))
        saved = self.ask("POST", "endpoints/slow", dict(endpoint="GET /orders", offsetMs=250, reason="report"),
                         status=200, scoped=True)
        self.same(saved, dict(offsetMs=250))
        for spelling in (route, "endpoints/slow?endpoint=GET%2520%252Forders"):
            self.same(self.ask("GET", spelling, status=200, scoped=True), dict(offsetMs=250, reason="report"))

    def test_tasks(self):
        for path in ("tasks", "tasks/grouped"):
            self.refuse(path, *BROKEN, *PAGED)
        self.refuse("tasks/grouped", dict(WINDOW, **PAGE, rootFilter=[]))
        self.refuse("tasks/task", dict(WINDOW, **PAGE), b"{")
        self.refuse("tasks/task?task=cleanup", *BROKEN, *PAGED)
        self.rows("tasks", "recordedAt")

    def test_ai(self):
        for path in ("ai-traces/grouped", "ai-conversations/grouped", "ai-users/grouped"):
            self.refuse(path, *BROKEN, *PAGED, dict(WINDOW, **PAGE, search=5))
        self.refuse("ai-conversations/grouped", dict(WINDOW, **PAGE, flaggedOnly="yes"))
        self.refuse("ai-traces/trace", dict(WINDOW, **PAGE), b"{")
        self.refuse("ai-traces/trace?traceName=assistant", *BROKEN, *PAGED)
        self.rows("ai-traces", "recordedAt")
        self.refuse("ai-conversations/conversation", *BROKEN, {}, WINDOW, dict(WINDOW, conversationId=""),
                    dict(WINDOW, conversationId=5))
        self.post("ai-conversations/conversation", 404, conversationId="nobody")

    def test_spans(self):
        self.refuse("spans/search", *BROKEN, *PAGED, dict(WINDOW, **PAGE, kind="server"),
                    dict(WINDOW, **PAGE, status=1.5), dict(WINDOW, **PAGE, minDurationMs="1"),
                    dict(WINDOW, **PAGE, attributeFilters={}))
        self.refuse("spans/series", *BROKEN, dict(WINDOW, maxBuckets="many"), dict(WINDOW, attribute=5))
        self.refuse("spans/distribution", *BROKEN, dict(WINDOW, bins="many"), dict(WINDOW, kind=2**31))
        value = dict(key="region", value="south")
        unusable = [dict(fromDate=None), dict(toDate=None), REVERSED, MONTH, dict(traceId="trace"),
                    dict(traceId="0" * 32), dict(kind=6), dict(kind=-1), dict(status=3),
                    dict(attributeFilters=[value] * 11), dict(minDurationMs=-1), dict(maxDurationMs=1e19),
                    dict(minDurationMs=5, maxDurationMs=2), dict(attributeFilters=[dict(key='a"b', value="c")]),
                    dict(attributeFilters=[dict(key="a" * 257, exists=True)]),
                    dict(attributeFilters=[dict(key="region")]),
                    dict(kind=6, attributeFilters=[dict(key="region")])]
        for path in ("spans/search", "spans/series", "spans/distribution"):
            for fields in unusable:
                self.post(path, 422, **fields)
            self.refuse(path, PAGE, status=422)
            self.post(path, fromDate=iso(AT - 31 * 86400 - 240), toDate=iso(AT))
        for path in ("spans/series", "spans/distribution"):
            self.post(path, 422, attribute="a\\b")
            self.post(path, 422, attribute="a" * 257)
            self.refuse(path, dict(WINDOW, traceId=f" {UUID(TRACE)} ".upper(), kind=5, status=2, minDurationMs=5,
                                   attributeFilters=[dict(key="", value=""), dict(key="region", exists=True)]),
                        status=200)

    def test_traces(self):
        at = "?at=" + iso(AT)
        for path in ("spans/traces/unknown" + at, f"spans/traces/{TRACE[:-1]}" + at, f"spans/traces/{'0' * 32}" + at,
                     f"spans/traces/{UUID(TRACE)}" + at, f"spans/traces/{TRACE}", f"spans/traces/{TRACE}?at=today",
                     f"spans/traces/{TRACE}?at={iso(AT)[:-1]}", f"spans/traces/{TRACE}?at={AT}"):
            self.ask("GET", path, status=400, scoped=True)
        self.ask("GET", f"spans/traces/{TRACE.upper()}{at[:-1]}.5%2B02:00", status=404, scoped=True)
        span = TRACE[:16]
        for path in (f"unknown/spans/{span}/attributes" + at, f"{'0' * 32}/spans/{span}/attributes" + at,
                     f"{TRACE}/spans/unknown/attributes" + at, f"{TRACE}/spans/{span[:-1]}/attributes" + at,
                     f"{TRACE}/spans/{TRACE[:24]}/attributes" + at, f"{TRACE}/spans/{span}/attributes",
                     f"{TRACE}/spans/{span}/attributes?at=today"):
            self.ask("GET", "spans/traces/" + path, status=400, scoped=True)
        for found in (span, TRACE.upper(), "0" * 16):
            self.ask("GET", f"spans/traces/{TRACE}/spans/{found}/attributes" + at, status=404, scoped=True)
        for path in ("unknown", TRACE[:-1], "0" * 32, "00000000-0000-0000-0000-000000000000"):
            self.post("distributed-traces/" + path, 400)
            self.refuse("distributed-traces/" + path, b"{")
        route = "distributed-traces/" + f" {UUID(TRACE)} ".replace(" ", "%20").upper()
        self.refuse(route, b"{", b"[]", dict(recordedAt="today"), dict(recordedAt=5))
        for body in (b"", {}, dict(recordedAt=None), dict(recordedAt=iso(AT))):
            self.same(self.ask("POST", route, body, status=200, scoped=True), dict(traceId=TRACE, nodes=[]))

    def test_profiles(self):
        shop = dict(WINDOW, serviceName="shop", type="cpu", intervalMinutes=1)
        self.refuse("profiles/grouped", *BROKEN, *PAGED, dict(WINDOW, **PAGE, search=5))
        self.refuse("profiles/types", *BROKEN, {}, WINDOW, dict(WINDOW, serviceName=""), dict(WINDOW, serviceName=5))
        for path in ("profiles/dimensions", "profiles/labels"):
            self.refuse(path, *BROKEN, {}, dict(shop, type=""), dict(shop, serviceName=""), dict(shop, type=5))
        for path in ("profiles/flamegraph", "profiles/top", "profiles/pprof", "profiles/series/breakdown"):
            asked = dict(shop, dimension="server_name") if path.endswith("breakdown") else shop
            self.refuse(path, *BROKEN, {}, dict(asked, type=""), dict(asked, serviceName=""),
                        dict(asked, serviceName="", labels=dict(secret="checkout"), appVersion="v" * 201),
                        dict(asked, labels=dict(secret="checkout")), dict(asked, labels={"e" * 101: "checkout"}),
                        dict(asked, labels={"": "checkout"}),
                        dict(asked, labels=dict(endpoint="checkout", secret="checkout")),
                        dict(asked, labels=dict(secret="checkout"), appVersion="v" * 201),
                        dict(asked, appVersion="v" * 201), dict(asked, serverName="h" * 201),
                        dict(asked, appVersion="é" * 201), dict(asked, labels=["endpoint"]),
                        dict(asked, labels=dict(endpoint=5)), dict(asked, isGauge="no"))
            within = dict(asked, labels=dict(endpoint="checkout"), appVersion="é" * 200, serverName="h" * 200)
            self.ask("POST", path, within, status=404 if path.endswith("pprof") else 200, scoped=True)
        self.refuse("profiles/series/breakdown", dict(shop, dimension=""), shop, dict(shop, dimension=5),
                    dict(shop, dimension="server_name", intervalMinutes="1"),
                    dict(shop, dimension="server_name", limit="ten"))
        self.refuse("profiles/top", dict(shop, limit="ten"))
        self.refuse("profiles/pprof", dict(shop, unit=5))
        self.refuse("profiles/series/breakdown", dict(shop, dimension="appVersion"), dict(shop, dimension="label:"))

    def test_logs(self):
        chart = dict(WINDOW, attribute=dict(scope="log", key="ms"))
        for path, asked in (("logs/histogram", WINDOW), ("logs/attribute-series", chart),
                            ("logs/attribute-distribution", chart)):
            self.refuse(path, *BROKEN, dict(asked, distributedTraceId=TRACE), dict(asked, excludeTraceId=True),
                        dict(asked, distributedTraceId=None, traceId=5), dict(asked, minSeverity=256),
                        dict(asked, minSeverity=-1), dict(asked, wholeTrace="yes"),
                        dict(asked, attributeFilters=dict(key="region")), dict(asked, traceId="trace"),
                        dict(asked, traceId=TRACE[:-1]), dict(asked, traceId="0" * 32),
                        dict(asked, traceId="trace", wholeTrace=True),
                        dict(asked, wholeTrace=True), dict(asked, wholeTrace=True, serviceName="orders"),
                        dict(asked, **MONTH, search="order", traceId="trace"))
            self.refuse(path, dict(asked, **REVERSED), dict(asked, **REVERSED, traceId="trace"),
                        dict(asked, **MONTH, search="order"), dict(asked, **MONTH, search="order", searchType="body"),
                        dict(asked, **MONTH, search="order", wholeTrace=True), status=422)
            for body in (dict(asked, traceId=f" {UUID(TRACE)} ".upper(), wholeTrace=True),
                         dict(asked, **MONTH, search="order", minSeverity=9),
                         dict(asked, **MONTH, search="order", searchType="trace"),
                         dict(asked, **MONTH, search="order", attributeFilters=[dict(key="region", value="South")])):
                self.ask("POST", path, body, status=200, scoped=True)
        self.refuse("logs/histogram", dict(WINDOW, maxBuckets="many"))
        self.refuse("logs/attribute-series", dict(chart, maxBuckets="many"))
        self.refuse("logs/attribute-distribution", dict(chart, bins="many"))
        for path in ("logs/attribute-series", "logs/attribute-distribution"):
            self.refuse(path, dict(chart, attribute="ms"), dict(chart, attribute=dict(scope=5)))
            self.refuse(path, WINDOW, dict(WINDOW, attribute={}), dict(WINDOW, attribute=dict(key="ms")),
                        dict(WINDOW, attribute=dict(scope="span", key="ms")),
                        dict(WINDOW, attribute=dict(scope="Log", key="ms")),
                        dict(WINDOW, attribute=dict(scope="log")), dict(WINDOW, attribute=dict(scope="log", key="")),
                        dict(WINDOW, attribute=dict(scope="log", key="k" * 257)),
                        dict(WINDOW, attribute=dict(scope="log", key="é" * 129)),
                        dict(REVERSED, attribute=dict(scope="span")),
                        dict(WINDOW, attribute=dict(scope="span"), traceId="trace"),
                        dict(WINDOW, attribute=dict(scope="log"), wholeTrace=True), status=422)
            for scope, key in (("resource", "service.name"), ("scope", "k" * 256), ("log", "é" * 128),
                               ("log", 'a"b\\c')):
                self.ask("POST", path, dict(WINDOW, attribute=dict(scope=scope, key=key)), status=200, scoped=True)

    def test_sessions(self):
        self.refuse("sessions", *BROKEN, *PAGED, dict(WINDOW, **PAGE, ruleId="first"),
                    dict(WINDOW, **PAGE, triggerId=5), dict(WINDOW, **PAGE, attributeFilters={}))
        self.rows("sessions", "startedAt")
        self.ask("GET", "sessions/unknown/recording", status=400, scoped=True)
        for spelling in (MISSING, *SPELLINGS):
            self.ask("GET", f"sessions/{spelling}/recording", status=404, scoped=True)
            self.ask("GET", f"sessions/{spelling}/recording?startedAt=today", status=404, scoped=True)
        self.c.call("POST", "report", frame(), token=self.c.ingest)
        self.same(self.post("sessions/" + SESSION, startedAt=iso(AT)), SESSION, lambda found: found["session"]["id"])
        self.post(f"sessions/{UUID(SESSION).hex}", startedAt=iso(AT))
        self.ask("GET", f"sessions/urn:uuid:{SESSION}/recording?startedAt=today", status=200, scoped=True)

    def test_timeline(self):
        window = f"from={iso(AT - 60)}&to={iso(AT + 60)}"
        day = f"from={iso(AT - 86400)}&to={iso(AT)}"
        for query in (f"unknown/timeline?{window}", f"unknown/timeline?{day}&anchor=middle",
                      f"{MISSING[:-1]}/timeline?{window}", f"{SESSION}/timeline", f"{SESSION}/timeline?anchor=middle",
                      f"{SESSION}/timeline?from={iso(AT)}", f"{SESSION}/timeline?to={iso(AT)}",
                      f"{SESSION}/timeline?from=today&to={iso(AT)}", f"{SESSION}/timeline?from={AT - 60}&to={AT}",
                      f"{SESSION}/timeline?from={iso(AT)}&to={iso(AT - 1)}",
                      f"{SESSION}/timeline?from={iso(AT)}&to={iso(AT - 1)}&anchor=middle",
                      f"{SESSION}/timeline?{window}&anchor=middle", f"{SESSION}/timeline?{window}&anchor=",
                      f"{SESSION}/timeline?{window}&anchor=END"):
            self.ask("GET", "sessions/" + query, status=400, scoped=True)
        self.ask("GET", f"sessions/{SESSION}/timeline?{day}&anchor=middle", status=422, scoped=True)
        for query in (f"{SESSION}/timeline?{window}", f"{SESSION}/timeline?{window}&anchor=end",
                      f"{SESSION}/timeline?{window}&anchor=start", f"{SESSION}/timeline?from={iso(AT)}&to={iso(AT)}",
                      *(f"{spelling}/timeline?{window}" for spelling in SPELLINGS)):
            self.same(self.ask("GET", "sessions/" + query, status=200, scoped=True),
                      dict(logs=[], actions=[], truncated=False))

    def test_issues(self):
        path = "exception-stack-traces"
        self.refuse(path, *BROKEN, *PAGED, dict(WINDOW, **PAGE, includeArchived="yes"),
                    dict(WINDOW, **PAGE, search=5))
        self.refuse(path + "/unarchive", b"", b"{", b"[]", {}, dict(hashes=[]), dict(hashes=None),
                    dict(hashes="first"), dict(hashes=[5]), dict(hashes=dict(first=True)))
        self.refuse(path + "/unarchive", dict(hashes=["first"] * 101), status=422)
        self.same(self.ask("POST", path + "/unarchive", dict(hashes=["first"] * 100), status=200, scoped=True),
                  dict(unarchived=100))
        self.rows(path + "/by-id", "recordedAt")
        self.c.call("POST", "report", frame(), token=self.c.ingest)
        for body in (b"", b"{", b"[]", {}, dict(pagination=dict(page=0, pageSize=500))):
            self.ask("POST", path + "/unknown", body, status=404, scoped=True)
        entry, = self.post(path)["data"]
        issue = self.post(path + "/" + entry["exceptionHash"])["occurrences"][0]["id"]
        for body in (b"", b"{", {}, dict(pagination=dict(page=0, pageSize=500)), dict(WINDOW, pagination="first")):
            self.same(self.ask("POST", path + "/" + entry["exceptionHash"], body, status=200, scoped=True),
                      dict(page=1, pageSize=20, total=1, totalPages=1), lambda found: found["pagination"])
        for spelling in (issue, UUID(issue).hex, "urn:uuid:" + issue):
            for body in (b"", b"{", dict(recordedAt=iso(AT))):
                self.same(self.ask("POST", f"{path}/by-id/{spelling}", body, status=200, scoped=True), issue,
                          lambda found: found["exception"]["id"])
        self.same(self.post("endpoints/" + UUID(ROOT).hex, recordedAt=iso(AT)), ROOT,
                  lambda found: found["endpoint"]["id"])


if __name__ == "__main__":
    unittest.main()
