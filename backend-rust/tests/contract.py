import gzip
import json
import os
from pathlib import Path
import re
import secrets
import tempfile
import unittest
import uuid

from profiles import otlp
from server import AT, CLICKHOUSE, PAGE, REGISTRATION, TRACE, WINDOW, fresh, iso, logs, metrics, serve
from traces import batch


class Contract(unittest.TestCase):
    def setUp(self):
        self.c = self.enterContext(fresh())
        self.call = self.c.call

    def test_registration_rollback(self):
        for bad in [b"{", {}, dict(REGISTRATION, password="tiny"),
                    dict(REGISTRATION, framework=""), dict(REGISTRATION, framework="other")]:
            self.call("POST", "register", bad, status=400)
            self.assertEqual(self.call("GET", "has-organizations"), {"hasOrganizations": False})
        b = self.c.register()
        self.assertEqual(b["organizations"][0]["role"], "owner")
        self.assertEqual(b["projects"][0]["id"], self.c.project)
        self.assertTrue(self.call("GET", "has-organizations")["hasOrganizations"])
        self.call("POST", "register", REGISTRATION, status=409)

    def test_login(self):
        self.call("POST", "login", b"x" * 65537, status=413)
        self.c.register()
        for bad in [b"{", {}, dict(REGISTRATION, password="incorrect")]:
            self.assertEqual(self.call("POST", "login", bad, status=401),
                             {"error": "Invalid email or password"})
        self.call("POST", "login", dict(REGISTRATION, scope="other"), status=400)
        b = self.call("POST", "login", REGISTRATION)
        self.assertEqual(self.call("GET", "projects", token=b["token"]), b["projects"])
        self.assertEqual(self.call("GET", "me/login-bundle")["user"], b["user"])

    def test_access(self):
        self.c.register()
        for token in ["", "invalid", self.c.ingest]:
            self.call("GET", "projects", token=token, status=401)
        self.call("POST", "otel/v1/logs", logs(1), status=401)
        self.call("POST", "logs", {}, status=400)
        self.call("POST", "logs?projectId=" + str(uuid.uuid4()), {}, status=403)
        self.call("POST", "projects", dict(name="!", framework="gin"), scoped=True, status=422)
        self.call("POST", "projects", dict(name="New", framework="gin", organizationId=999),
                  scoped=True, status=403)

    def test_preferences(self):
        self.c.register()
        pref = "me/preferences"
        default = dict(layout="tree", parentBox=False, selfTime=False, breakdown=False)
        self.assertEqual(self.call("GET", pref), dict(spanViewer=default, language=dict(locale="")))
        for key, bad in [("language", dict(locale="es")), ("span-viewer", dict(layout="pie"))]:
            self.call("PUT", pref + "/" + key, bad, status=422)
            self.call("PUT", pref + "/" + key, b"{", status=400)
        viewer = dict(default, layout="flame", parentBox=True)
        self.call("PUT", pref + "/span-viewer", viewer)
        for locale in ["zh-CN", "en", ""]:
            self.call("PUT", pref + "/language", dict(locale=locale))
            self.assertEqual(self.call("GET", pref), dict(spanViewer=viewer, language=dict(locale=locale)))

    def test_filters(self):
        self.c.register()
        def create(name, query, status=422):
            return self.call("POST", "saved-filters", dict(name=name, query=query, page="logs"),
                             scoped=True, status=status)
        for name, query in [("", "search=a"), ("a"*101, "search=b"), ("x", "projectId=a"),
                            ("x", "search=%xy"), ("x", "search="+"a"*8190)]:
            create(name, query)
        row = create("  Errors ", "?service=A%20B&attr=b&projectId=x&attr=a&from=", 201)
        self.assertEqual(row["query"], "attr=b&attr=a&service=A+B")
        self.assertEqual(row["name"], "Errors")
        create("errors", "search=x")
        path = f"saved-filters/{row['id']}"
        self.call("PUT", path, dict(name="Warnings"), scoped=True)
        data = self.call("GET", "saved-filters?page=logs", scoped=True)["data"]
        self.assertEqual((data[0]["name"], data[0]["createdByName"]), ("Warnings", "Owner"))
        self.call("DELETE", path, scoped=True)
        self.call("DELETE", path, scoped=True, status=404)
        self.assertEqual(self.call("GET", "saved-filters?page=logs", scoped=True), {"data": []})
        # Names are compared under Unicode simple case folding, where a final sigma is a sigma.
        create("ΟΔΟΣ", "search=a", 201)
        create("οδος", "search=a")
        create("οδοσ", "search=a")
        create("Straße", "search=a", 201)
        create("STRASSE", "search=a", 201)

    def test_otlp(self):
        self.c.register()
        path = "otel/v1/logs"
        for body, headers in [(b"{", {}), (b"bad", {"Content-Encoding": "gzip"}),
                              (b"\x80", {"Content-Type": "application/x-protobuf"})]:
            self.call("POST", path, body, headers=headers, token=self.c.ingest, status=400)
        self.call("POST", path, gzip.compress(b" " * (10*1024*1024+1)),
                  headers={"Content-Encoding": "gzip"}, token=self.c.ingest, status=413)
        batch = logs(1)
        record = batch["resourceLogs"][0]["scopeLogs"][0]["logRecords"][0]
        record["observedTimeUnixNano"] = record.pop("timeUnixNano")
        record["attributes"].append(dict(key="traceway.debug_ids", value=dict(stringValue="private")))
        record.update(traceId=TRACE.upper(), eventName="purchase", severityText="warning")
        self.call("POST", path, gzip.compress(json.dumps(batch).encode()),
                  headers={"Content-Encoding": "gzip"}, token=self.c.ingest)
        row, = self.c.query()["data"]
        self.assertEqual(row["logAttributes"], {"region": "South", "ms": "0", "event.name": "purchase"})
        self.assertEqual((row["traceId"], row["timestamp"], row["severityText"]), (TRACE, iso(AT), "WARNING"))

    def test_field_names(self):
        """protojson takes a field by its JSON name or by its name in the .proto file."""
        def snake(value):
            if isinstance(value, list):
                return [snake(v) for v in value]
            if not isinstance(value, dict):
                return value
            return {re.sub("[A-Z]", lambda m: "_"+m[0].lower(), k): snake(v) for k, v in value.items()}
        self.c.register()
        for signal, body in [("v1/logs", logs(2)), ("v1/traces", batch()), ("v1/metrics", metrics()), ("v1development/profiles", otlp())]:
            self.assertNotEqual(snake(body), body)
            self.call("POST", "otel/"+signal, snake(body), token=self.c.ingest)
        rows = self.c.query()["data"]
        self.assertEqual([(r["body"], r["traceId"], r["logAttributes"]) for r in rows],
                         [("Order 1", TRACE, dict(region="South", ms="1")), ("Order 0", TRACE, dict(region="South", ms="0"))])
        trace = self.call("GET", f"spans/traces/{TRACE}?at={iso(AT)}", scoped=True)
        self.assertEqual([s["name"] for s in trace["spans"]], ["request", "SELECT", "nested", "job"])
        names = self.call("GET", f"metrics/discover?from={iso(AT-60)}&to={iso(AT+180)}", scoped=True)["metrics"]
        self.assertEqual([m["name"] for m in names], ["temp"])
        profile, = self.call("POST", "profiles/grouped", {**WINDOW, **PAGE}, scoped=True)["data"]
        self.assertEqual((profile["serviceName"], profile["type"], profile["totalValue"]), ("shop", "goroutines", 8))

    def test_log_query(self):
        self.c.register()
        self.call("POST", "otel/v1/logs", logs(4), token=self.c.ingest)
        page = self.c.query(pagination=dict(page=2, pageSize=3))
        self.assertEqual(page["pagination"], dict(page=2, pageSize=3, total=4, totalPages=2))
        self.assertEqual(page["data"][0]["body"], "Order 0")
        for selector, total in [({"search":"ORDER 2"}, 1), ({"minSeverity":17}, 2),
                                ({"serviceName":"other"}, 0), ({"scopeName":"checkout"}, 4),
                                ({"traceId":TRACE}, 4), ({"fromDate":iso(AT+2), "toDate":iso(AT+2)}, 1)]:
            self.assertEqual(self.c.query(**selector)["pagination"]["total"], total)
        for f, total in [(dict(key="ms", value="1"), 1), (dict(key="missing", exists=True), 0),
                         (dict(key="region", value="OUT", contains=True), 4),
                         (dict(key="missing", exclude=True, exists=True), 4), (dict(key="region", exists=True), 4),
                         (dict(key="region", exclude=True, exists=True), 0),
                         (dict(key="ms", value="1", exclude=True), 3), (dict(key="region", value="north"), 0),
                         (dict(key="missing", value="x"), 0), (dict(key="missing", value="x", exclude=True), 4),
                         # A ClickHouse map reads '' for a key it does not have.
                         (dict(key="missing", value=""), 4 if CLICKHOUSE else 0)]:
            self.assertEqual(self.c.query(attributeFilters=[dict(scope="log", **f)])["pagination"]["total"], total)
        histogram = self.call("POST", "logs/histogram", WINDOW, scoped=True)
        self.assertEqual(histogram["total"], 4)
        self.assertEqual(sum(r["error"] for r in histogram["buckets"]), 2)
        other = self.call("POST", "projects", dict(name="Other", framework="gin"), scoped=True, status=201)
        self.c.project = other["id"]
        self.assertEqual(self.c.query()["pagination"]["total"], 0)
        self.assertEqual(self.c.query(traceId=TRACE, wholeTrace=True)["pagination"]["total"], 4)

    def test_log_levels(self):
        self.c.register()
        start = AT // 60 * 60
        rows = [(0, "CRITICAL", 0), (0, "", 21), (0, "warning", 9), (0, "odd", 17), (0, "", 0),
                (4, "", 1), (4, "Debug", 0), (4, "", 12), (5, "ERROR", 0), (65, "", 20)]
        body = logs(1)
        body["resourceLogs"][0]["scopeLogs"][0]["logRecords"] = [
            dict(timeUnixNano=str((start + at) * 10**9 + 900000000), severityText=text, severityNumber=number,
                 body=dict(stringValue="x")) for at, text, number in rows]
        self.call("POST", "otel/v1/logs", body, token=self.c.ingest)
        window = dict(fromDate=iso(start), toDate=iso(start + 300))
        for extra, buckets in [({}, {0: dict(fatal=2, warn=1, error=1, unknown=1, trace=1, debug=1, info=1),
                                     5: dict(error=1), 65: dict(error=1)}),
                               (dict(maxBuckets=10), {0: dict(fatal=2, warn=1, error=2, unknown=1, trace=1, debug=1, info=1),
                                                      60: dict(error=1)}),
                               (dict(minSeverity=17), {0: dict(fatal=1, error=1), 65: dict(error=1)})]:
            got = self.call("POST", "logs/histogram", dict(window, **extra), scoped=True)
            self.assertEqual({b["start"]: {k: n for k, n in b.items() if n and k != "start"}
                              for b in got["buckets"] if any(n for k, n in b.items() if k != "start")},
                             {iso(start + at): levels for at, levels in buckets.items()})
            self.assertEqual(got["total"], sum(sum(levels.values()) for levels in buckets.values()))

    def test_metrics(self):
        self.c.register()
        self.call("POST", "otel/v1/metrics", metrics(), token=self.c.ingest)
        q = dict(name="temp")
        body = {"from": WINDOW["fromDate"], "to": WINDOW["toDate"], "wholeRange": True,
                "queries": [dict(q, aggregation=a) for a in ["avg","min","max","sum","count","last"]]
                + [dict(q, groupBy="room"), dict(q, tagFilters={"room":"B"})]}
        results = self.call("POST", "metrics/query", body, scoped=True)["results"]
        self.assertEqual([r["series"]["__all__"][0]["value"] for r in results[:6]], [1,0,2,3,3,2])
        chart = {**body,"wholeRange":False,"intervalMinutes":7,"queries":[dict(q,aggregation="sum")]}
        points = self.call("POST", "metrics/query", chart, scoped=True)["results"][0]["series"]["__all__"]
        self.assertEqual(sum(p["value"] for p in points),3)
        self.assertEqual(points[0]["timestamp"], iso(AT//420*420))
        self.assertEqual(results[4]["unit"], "count")
        self.assertEqual(results[6]["series"]["A"], [{"timestamp": WINDOW["fromDate"], "value":1}])
        self.assertEqual(results[7]["series"], {})
        self.assertEqual(self.call("GET", "metrics/discover/instances", scoped=True)["instances"], ["orders"])
        self.assertEqual(self.call("GET", "metrics/discover/tags?name=temp&key=room", scoped=True)["values"], ["A"])
        discovered, = self.call("GET", "metrics/discover", scoped=True)["metrics"]
        self.assertEqual(discovered["unit"], "C")
        self.assertEqual(sorted(discovered["tagKeys"]), ["room", "server_name"])
        for bad in [dict(queries=[dict(q, aggregation="bad")]), dict(queries=[q]*51),
                    dict(to=iso(AT-100)), dict(queries=[{}]), dict(queries=[dict(q, tagFilters={
                        str(i):"x" for i in range(21)})])]:
            self.call("POST", "metrics/query", dict(body, **bad), scoped=True, status=422)

    def test_login_limit(self):
        for _ in range(10):
            self.call("POST", "login", {}, status=401)
        self.call("POST", "login", {}, status=429)

    def test_query_errors(self):
        self.c.register()
        for extra, code in [(dict(traceId="bad"), 400), (dict(wholeTrace=True), 400),
                            (dict(distributedTraceId=TRACE), 400), (dict(pagination=dict(page=1,pageSize=501)), 400),
                            (dict(fromDate=iso(AT-90000),search="Order"), 422)]:
            self.call("POST", "logs", {**WINDOW, **PAGE, **extra}, scoped=True, status=code)
        self.call("POST", "logs/histogram", dict(WINDOW, toDate=iso(AT-100)), scoped=True, status=422)


class Persistence(unittest.TestCase):
    def test_restart(self):
        key = secrets.token_hex(32)
        with tempfile.TemporaryDirectory() as d:
            with serve(os.environ["SERVER"], Path(d), key) as c:
                c.register()
                c.call("PUT", "me/preferences/language", dict(locale="zh-CN"))
                from issues import batch, ID, HASH
                from traces import batch as spans
                c.call("POST", "otel/v1/logs", batch(), token=c.ingest)
                c.call("POST", "otel/v1/traces", spans(), token=c.ingest)
                c.call("POST", "otel/v1/metrics", metrics(), token=c.ingest)
                pat = c.call("POST", "personal-access-tokens", dict(name="test"), status=201)
                login = c.call("POST", "login", dict(REGISTRATION, scope="traceway:read"))
            with serve(os.getenv("RESTART", os.environ["SERVER"]), Path(d), key) as other:
                other.token, other.project = c.token, c.project
                self.assertEqual(other.call("GET", "me/preferences")["language"]["locale"], "zh-CN")
                self.assertEqual(other.query()["pagination"]["total"], 6)
                other.call("GET", "projects", token=pat["token"])
                rotated = other.call("POST", "auth/token", dict(
                    grant_type="refresh_token", refresh_token=login["refreshToken"]))
                self.assertEqual(rotated["scope"], "traceway:read")
                issue = other.call("POST", "exception-stack-traces/by-id/" + ID,
                                   dict(recordedAt=iso(AT+1)), scoped=True)
                self.assertEqual(issue["exception"]["exceptionHash"], HASH)
                rows = other.call("POST", "spans/search", {**PAGE, **WINDOW}, scoped=True)
                self.assertEqual(rows["pagination"]["total"], 4)
                raw = other.call("GET", f"otel/spans/{TRACE}/{1:016x}?at={iso(AT)}", scoped=True)
                self.assertTrue(raw)
                query = {"from":WINDOW["fromDate"], "to":WINDOW["toDate"], "wholeRange": True,
                         "queries":[dict(name="temp", aggregation="sum")]}
                result, = other.call("POST", "metrics/query", query, scoped=True)["results"]
                self.assertEqual(result["series"]["__all__"][0]["value"], 3)
                other.call("POST", "login", REGISTRATION)


if __name__ == "__main__":
    unittest.main(verbosity=2)
