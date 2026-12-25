"""Search text is matched literally: %, _ and \\ are not LIKE wildcards."""
from http.server import BaseHTTPRequestHandler, HTTPServer
import json
import os
import threading
import time
import unittest

from server import AT, PAGE, SQLITE_TELEMETRY, WINDOW, fresh, iso

RULES = ["Disk 100% full", "Disk 1000 full", "snake_case", "snakeXcase", "path C:\\temp",
         "path C:/temp", "ÉCART type", "écart type"]
BODIES = ["load 100% now", "load 1000 now", "user_id set", "userXid set", "dir C:\\temp\\", "dir C:/temp/",
          "Écart type"]
CLICKHOUSE = json.loads(os.getenv("TEST_DATABASES", "{}")).get("DB_TYPE") == "postgres"


class Sink(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_POST(self):
        self.rfile.read(int(self.headers["Content-Length"]))
        self.send_response(200)
        self.end_headers()


class Literals(unittest.TestCase):
    def setUp(self):
        self.sink = HTTPServer(("127.0.0.1", 0), Sink)
        threading.Thread(target=self.sink.serve_forever, daemon=True).start()
        self.addCleanup(self.sink.server_close)
        self.addCleanup(self.sink.shutdown)
        self.server = fresh()
        self.c = self.server.__enter__()
        self.addCleanup(self.server.__exit__, None, None, None)
        self.c.register()

    def test_history(self):
        url = f"http://127.0.0.1:{self.sink.server_port}/"
        channel = self.c.call("POST", "notification-channels", dict(name="Sink", channelType="webhook",
                              config=dict(url=url)), scoped=True, status=201)
        for name in RULES:
            self.c.call("POST", "notification-rules", dict(name=name, channelId=channel["id"],
                        ruleType="new_error", config={}), scoped=True, status=201)
        row = dict(recordedAt=iso(time.time()), stackTrace="Boom: failure")
        self.c.call("POST", "report", dict(collectionFrames=[dict(stackTraces=[row])]), token=self.c.ingest)

        def history(search):
            return self.c.call("POST", "notification-history", dict(PAGE, search=search), scoped=True)

        def found(search):
            rows = history(search)
            self.assertEqual(rows["pagination"]["total"], len(rows["data"]))
            return sorted(r["ruleName"] for r in rows["data"])
        # Rows still arrive between the count and the list.
        for _ in range(100):
            if len(history("")["data"] or []) == len(RULES):
                break
            time.sleep(.1)
        self.assertEqual(found(""), sorted(RULES))
        for page, size, rows in [(1, 3, 3), (3, 3, 2), (4, 3, 0), (1, 8, 8), (2, 8, 0), (2, 4, 4), (1, 100, 8)]:
            body = dict(pagination=dict(page=page, pageSize=size), search="")
            got = self.c.call("POST", "notification-history", body, scoped=True)
            self.assertEqual((len(got["data"] or []), got["pagination"]),
                             (rows, dict(page=page, pageSize=size, total=8, totalPages=-(-8 // size))))
        accents = ["ÉCART type", "écart type"]
        for search, names in [
                ("100%", ["Disk 100% full"]), ("%", ["Disk 100% full"]), ("0% F", ["Disk 100% full"]),
                ("100", ["Disk 100% full", "Disk 1000 full"]), ("%%", []),
                ("_", ["snake_case"]), ("E_C", ["snake_case"]), ("e_case", ["snake_case"]),
                ("snake", ["snakeXcase", "snake_case"]), ("__", []),
                ("\\", ["path C:\\temp"]), ("c:\\T", ["path C:\\temp"]), ("\\%", []), ("\\_", []),
                ("\\\\", []), ("C:", ["path C:/temp", "path C:\\temp"]),
                ("ÉCART", accents), ("Écart", accents), ("écart", accents[SQLITE_TELEMETRY:]),
                ("É", accents), ("sInK", sorted(RULES)), ("boom", sorted(RULES)), ("absent", [])]:
            with self.subTest(search=search):
                self.assertEqual(found(search), names)

    def test_pages(self):
        org = self.c.call("GET", "projects")[0]["organizationId"]
        root = f"organizations/{org}/"
        policy = dict(name="Night", definition=dict(steps=[dict(delayMinutes=2, targets=[dict(type="user", id=1)])]))
        self.c.call("POST", root + "escalation-policies", policy, scoped=True, status=201)
        channel = self.c.call("POST", "notification-channels", dict(name="Page", channelType="escalation",
                              config=dict(policyId=1)), scoped=True, status=201)
        for name in RULES:
            self.c.call("POST", "notification-rules", dict(name=name, channelId=channel["id"],
                        ruleType="new_error", config={}), scoped=True, status=201)
        row = dict(recordedAt=iso(time.time()), stackTrace="Boom: 50% of a_b")
        self.c.call("POST", "report", dict(collectionFrames=[dict(stackTraces=[row])]), token=self.c.ingest)

        def pages(search):
            return self.c.call("POST", root + "overview/pages", dict(PAGE, search=search), scoped=True)

        def found(search):
            rows = pages(search)
            self.assertEqual(rows["pagination"]["total"], len(rows["data"]))
            return sorted(r["ruleName"] for r in rows["data"])
        for _ in range(100):
            if len(pages("")["data"] or []) == len(RULES):
                break
            time.sleep(.1)
        self.assertEqual(found(""), sorted(RULES))
        for search, names in [
                ("100%", ["Disk 100% full"]), ("0% F", ["Disk 100% full"]), ("%", ["Disk 100% full"]),
                ("%%", []), ("e_c", ["snake_case"]), ("_", ["snake_case"]), ("__", []),
                ("\\", ["path C:\\temp"]), ("C:\\T", ["path C:\\temp"]), ("\\%", []),
                ("snake", ["snakeXcase", "snake_case"]), ("BOOM", sorted(RULES)), ("boom dis", []),
                ("écart", ["écart type"]), ("ÉCART", ["écart type"]), ("absent", [])]:
            with self.subTest(search=search):
                self.assertEqual(found(search), names)

    def test_logs(self):
        rows = [dict(timeUnixNano=str((AT + i) * 10**9), severityNumber=9, body=dict(stringValue=body))
                for i, body in enumerate(BODIES)]
        for service in ["pay_ments", "payXments", "100%", "Écart", "1000"]:
            resource = dict(attributes=[dict(key="service.name", value=dict(stringValue=service))])
            self.c.call("POST", "otel/v1/logs", dict(resourceLogs=[dict(resource=resource,
                        scopeLogs=[dict(logRecords=rows if service == "1000" else rows[:1])])]),
                        token=self.c.ingest)

        def found(search, kind, key):
            for _ in range(100):
                rows = self.c.call("POST", "logs", dict(WINDOW, **PAGE, search=search, searchType=kind),
                                   scoped=True)
                if rows["pagination"]["total"] or search != "now":
                    break
                time.sleep(.1)
            return sorted({r[key] for r in rows["data"] or []})
        self.assertEqual(found("now", "body", "body"), BODIES[:2])
        for search, bodies in [
                ("100%", BODIES[:1]), ("% N", BODIES[:1]), ("%", BODIES[:1]), ("%%", []),
                ("_", BODIES[2:3]), ("R_I", BODIES[2:3]), ("__", []),
                ("\\", BODIES[4:5]), ("p\\", BODIES[4:5]), ("c:\\TEMP\\", BODIES[4:5]), ("\\%", []),
                ("C:", BODIES[4:6]), ("NOW", [] if CLICKHOUSE else BODIES[:2]),
                ("loa", [] if CLICKHOUSE else BODIES[:2]), ("load", BODIES[:2]), ("load 1", BODIES[:2]),
                ("1000", BODIES[1:2]), ("écart", [] if SQLITE_TELEMETRY else BODIES[6:]),
                ("Écart", BODIES[6:])]:
            with self.subTest(body=search):
                self.assertEqual(found(search, "body", "body"), sorted(bodies))
        for search, services in [
                ("y_m", ["pay_ments"]), ("_", ["pay_ments"]), ("%", ["100%"]), ("0%", ["100%"]),
                ("\\", []), ("MENTS", ["payXments", "pay_ments"]),
                ("écart", [] if SQLITE_TELEMETRY else ["Écart"]), ("Éc", ["Écart"])]:
            with self.subTest(service=search):
                self.assertEqual(found(search, "service", "serviceName"), services)


if __name__ == "__main__":
    unittest.main()
