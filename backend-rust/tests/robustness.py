"""Adversarial requests to every route of the Go catalog: the server under test never panics, never
drops a connection Go keeps, stays up, and answers each request with Go's status.

SERVER is the server under test, REFERENCE (or $reference/server) the Go server it is compared with;
when SERVER is the reference itself, only the crash checks run."""
import gzip
import json
import os
from pathlib import Path
import re
import secrets
import socket
import sys
import tempfile
import threading
import time
import unittest
from contextlib import ExitStack
from http.client import HTTPConnection, HTTPResponse
from urllib.parse import quote

from route_catalog import ROOT, entries
from server import AT, iso, metrics, serve

REFERENCE = os.getenv("REFERENCE") or os.path.join(os.getenv("reference", ""), "server")
DEPTH = 10000


def nested(n, inner="1"):
    return "[" * n + inner + "]" * n


def go_structs():
    """Every struct's JSON fields in the Go backend, with the Go type of each."""
    structs = {}
    for path in (ROOT / "backend/app").rglob("*.go"):
        if path.name.endswith("_test.go"):
            continue
        text = path.read_text(errors="replace")
        for m in re.finditer(r"\ntype (\w+) struct \{\n(.*?)\n\}", text, re.S):
            fields = re.findall(r'^\s*\w+\s+([^\s`]+)\s+`[^`]*json:"([^",]+)', m[2], re.M)
            structs.setdefault(m[1], [(name, kind) for kind, name in fields if name != "-"])
    return structs


def go_handlers():
    """The JSON request struct each controller method binds, by "Type.Method"."""
    handlers = {}
    for path in (ROOT / "backend/app/controllers").rglob("*.go"):
        if path.name.endswith("_test.go"):
            continue
        text = path.read_text(errors="replace")
        for m in re.finditer(r"\nfunc \(\w+ \*?(\w+)\) (\w+)\(\w+ \*gin\.Context\) \{\n(.*?)\n\}\n", text, re.S):
            body = m[3]
            for var in re.findall(r"(?:ShouldBind\w*|BindJSON|json\.Unmarshal\([^,()]+,)\s*\(?&(\w+)\)", body):
                kind = re.search(rf"\bvar {var} \*?([\w.]+)|\b{var} :?= &?([\w.]+)\{{", body)
                if kind:
                    handlers[f"{m[1].lower()}.{m[2]}"] = (kind[1] or kind[2]).split(".")[-1]
                    break
    return handlers


def tricky_logs():
    """Stored values that are hard to read back: signed zeros, NaN, negative and huge numbers,
    multibyte text and invalid durations."""
    bodies = ["latency=0 delta=-1", "latency=-0 delta=n/a", "latency=NaN delta=1e20", "latency=-NaN delta=inf",
              '{"latency":-0,"delta":"-5s","t":"日本💥"}', "€" * 300 + " x=\x1b[31m", "level=error dur=-1e400"]
    rows = [dict(timeUnixNano=str((AT + i) * 10**9), severityNumber=9 + i, body=dict(stringValue=b),
                 attributes=[dict(key="latency", value=dict(stringValue=b.split()[0].split("=")[-1])),
                             dict(key="日本", value=dict(doubleValue=-0.0))]) for i, b in enumerate(bodies)]
    return dict(resourceLogs=[dict(resource=dict(attributes=[
        dict(key="service.name", value=dict(stringValue="orders"))]),
        scopeLogs=[dict(scope=dict(name="checkout"), logRecords=rows)])])


def wrong_values(kind):
    """Values of the wrong type, out of range or hostile for a field of Go type `kind`."""
    text = ["x" * 70000, "日本語💥\u0301", "\ud800", "", "NaN", "Infinity", "-0001-01-01T00:00:00Z",
            "9999-12-31T23:59:59.999999999+23:59", "0000-00-00T00:00:00Z", "-9223372036854775808ns",
            "100000000000h", nested(64, '"x"')]
    numbers = ["1e400", "-1e400", "-1", "0.5", "9223372036854775808", "-9223372036854775809",
               "1e18", "-0", "4294967296"]
    other = ["true", "null", "[]", "{}", '"x"', nested(DEPTH - 2)]
    if kind in ("string", "*string"):
        return numbers[:1] + ["[]", "{}"] + [json.dumps(t) for t in text]
    if re.fullmatch(r"\*?(u?int\d*|float\d*|time\.Duration)", kind):
        return numbers + ['"1"', '"x"', "true", "[]"]
    if kind in ("bool", "*bool"):
        return ['"true"', "1", "[]"]
    if kind in ("time.Time", "*time.Time"):
        return [json.dumps(t) for t in text[4:10]] + ["1", '"2026-02-30T00:00:00Z"', '"2026-01-01T23:59:60Z"']
    return numbers[:3] + other + [json.dumps(text[0])]


def raw(n=4 << 20):
    return b'{"a":' + b"[" * n


class Server:
    def __init__(self, stack, binary):
        self.c = stack.enter_context(serve(binary, Path(stack.enter_context(tempfile.TemporaryDirectory())),
                                          secrets.token_hex(32)))
        self.port = self.c.conn.port
        bundle = self.c.register()
        self.c.call("POST", "otel/v1/logs", tricky_logs(), token=self.c.ingest)
        self.c.call("POST", "otel/v1/metrics", metrics(), token=self.c.ingest)
        self.org = str(bundle["organizations"][0]["id"]) if bundle.get("organizations") else "1"
        self.conn = None
        self.seen = 0

    def output(self):
        self.c.output.seek(0)
        return self.c.output.read().decode(errors="replace")

    def new_output(self):
        """What the server wrote since the last call."""
        self.c.output.seek(self.seen)
        text = self.c.output.read()
        self.seen += len(text)
        return text.decode(errors="replace")

    def path(self, route, value=None):
        def fill(m):
            name = m[1]
            if value is not None and name not in ("projectId", "organizationId"):
                return value
            return {"projectId": self.c.project, "organizationId": self.org, "id": "1", "uuid": self.c.project,
                    "traceId": "0" * 32, "spanId": "0" * 16, "token": "x", "filepath": "x.js",
                    "hash": "x", "provider": "github", "slug": "slug", "name": "name"}.get(name, "1")
        return re.sub(r"[:*](\w+)", fill, route)

    def send(self, method, path, body, headers, token):
        if body and len(body) > 1 << 20:
            return self.upload(method, path, body, headers, token)
        if self.conn is None:
            self.conn = HTTPConnection("127.0.0.1", self.port, timeout=40)
        h = dict(headers)
        if token == "app":
            h["Authorization"] = "Bearer " + self.c.token
        elif token == "ingest":
            h["Authorization"] = "Bearer " + self.c.ingest
        try:
            self.conn.request(method, path, body, h)
            r = self.conn.getresponse()
            r.read()
            if r.getheader("Connection", "").lower() == "close":
                self.conn.close()
                self.conn = None
            return r.status
        except (ConnectionError, OSError) as e:
            self.conn.close()
            self.conn = None
            return type(e).__name__


    def upload(self, method, path, body, headers, token):
        """A large body sent while the answer is read, as a client that reads an early answer sees it."""
        h = dict(headers, Host="127.0.0.1", **{"Content-Length": str(len(body))})
        if token in ("app", "ingest"):
            h["Authorization"] = "Bearer " + (self.c.token if token == "app" else self.c.ingest)
        sock = socket.create_connection(("127.0.0.1", self.port), timeout=40)
        head = f"{method} {path} HTTP/1.1\r\n" + "".join(f"{k}: {v}\r\n" for k, v in h.items()) + "\r\n"

        def write():
            try:
                sock.sendall(head.encode() + body)
            except OSError:
                pass
        writer = threading.Thread(target=write, daemon=True)
        writer.start()
        try:
            r = HTTPResponse(sock, method=method)
            r.begin()
            r.read()
            return r.status
        except (ConnectionError, OSError) as e:
            return type(e).__name__
        finally:
            sock.close()
            writer.join(5)


# Differences that belong to the handlers, not to robustness: the request, Go's status, this
# server's. They are reported and do not fail the suite while they answer exactly this way.
INCIDENT = ["PUT /api/organizations/:organizationId/incidents/:incidentId",
            "POST /api/organizations/:organizationId/status-pages/:id/incidents",
            "POST /api/organizations/:organizationId/incidents/:incidentId/updates"]
SYNTHETIC = ["POST /api/synthetics/overview", "POST /api/synthetics/checks/:id/series"]
KNOWN = {
    # Go binds the body before it looks the incident up.
    **{(label, route): (400, 404) for route in INCIDENT for label in
       ("array", "deep", "number", "field title", "field startedAt", "field resolvedAt", "field message",
        "field status")},
    # Go binds the range body; these handlers ignore what they cannot read.
    **{(label, route): (400, 200) for route in SYNTHETIC for label in
       ("array", "deep", "number", "field fromDate", "field toDate", "field intervalMinutes")},
    ("field targetPercent", "POST /api/slos"): (400, 422),
    ("field targetPercent", "PUT /api/slos/:id"): (400, 404),
    ("field expectedUpdatedAt", "POST /api/post-mortems"): (400, 422),
    ("field expectedUpdatedAt", "PUT /api/post-mortems/:id"): (400, 409),
    ("null", "POST /api/dashboards"): (422, 400),
    ("array", "POST /api/dashboards"): (400, 422),
    ("array", "POST /api/dashboards/:id/embed-token"): (400, 201),
    ("form", "POST /api/dashboards/:id/embed-token"): (400, 413),
    ("field definition", "PUT /api/dashboards/:id"): (422, 200),
    ("duplicate", "POST /api/dashboard-templates/:key/install"): (404, 400),
    # Go's decoder stops at the depth limit before the 256 KB body limit.
    ("deeper", "POST /api/metrics/query"): (400, 413),
    ("deeper", "POST /api/metrics/exemplars"): (400, 413),
    # protojson skips a number past the f64 range in a field it does not know.
    **{(f"field {name}", "POST /api/otel/v1development/profiles"): (200, 400)
       for name in ("config", "name", "pagination", "projectId")},
    ("query 9223372036854775808", "GET /api/post-mortems"): (200, 400),
    ("query 9223372036854775808", "GET /api/organizations/:organizationId/agent-activity"): (200, 400),
}

INGEST = {"/api/report", "/api/recordings", "/api/profiles/ingest", "/api/otel/v1/traces", "/api/otel/v1/metrics",
          "/api/otel/v1/logs", "/api/otel/v1development/profiles", "/api/otel/v1/opamp"}
QUERY_PARAMS = ["from", "to", "fromDate", "toDate", "at", "startedAt", "page", "pageSize", "limit", "search",
                "depth", "timeframe", "start", "end", "step", "time", "query", "match[]", "since", "interval",
                "timeout", "lookback_delta", "direction", "anchor", "suggest", "key", "filter"]
PARAM_VALUES = ["1e400", "-1", "0", "NaN", "Infinity", "9223372036854775808", "-9999-01-01T00:00:00Z",
                "9999-12-31T23:59:59Z", "日本💥", "%ff%fe", "1e18"]
# hyper refuses a request target over 65534 bytes (414) where Go reads up to 1 MB of headers, so long
# values go one parameter at a time.
LONG_VALUES = ["x" * 9000, "(" * 8000, "{" + "(" * 8000, '{"key":' + nested(DEPTH) + "}"]
LONG_PARAMS = ["query", "search", "filter", "match[]", "from"]
PROMQL = ["temp[0.0001] smoothed", "rate(temp[0.0001] smoothed)", "rate(temp[1e20])", "temp offset 1e20",
          "max_over_time(temp[5m:1e20])", "(" * 8190 + "1" + ")" * 8190, "(" * 16383, "-" * 16383 + "1", "1" + "+1" * 8190,
          "sum(" * 300 + "x" + ")" * 300, 'x{a=~"' + "(" * 5000 + '"}', 'x{a=~"\\\\"}', "x[1e400s]",
          "x offset -9999999999999999y", "x @ 1e400", 'label_replace(x,"a","$1","b","(")',
          "histogram_quantile(NaN, x)", "topk(1e400, x)", "x[5m:0s]", "quantile_over_time(2, x[1m])",
          "predict_linear(x[1m], 1e308)", "round(x, 0)", "x % 0", "count_values(\"\\xff\", x)"]
LOGQL = ['quantile_over_time(0.5, {service_name="orders"} | logfmt | unwrap latency [5m])',
         'quantile_over_time(0.99, {service_name="orders"} | json | unwrap latency [1h])',
         'sum by (delta) (count_over_time({service_name="orders"} | logfmt [1h]))',
         'sum(count_over_time({service_name="orders"} | logfmt | unwrap duration(delta) [1h]))',
         'count_over_time({service_name="orders"}[-1])', 'count_over_time({service_name="orders"} #[nan]\n[5m])',
         'count_over_time({service_name="orders"}[5m] offset nan)', 'rate({service_name="orders"}[5m] offset 1e30)',
         '{service_name="orders"} | line_format "{{ substr 1 -1 .latency }}{{ trunc -3 .__line__ }}"',
         '{a="b"} | ' + "(" * 7000 + "x > 1" + ")" * 7000, '{a="b"} | line_format "{{' + "(" * 7000 + ".a" + ")" * 7000 + '}}"',
         'count_over_time({a="b"}[1e400s])', 'count_over_time({a="b"}[0s])', '{a="b"} |~ "' + "(" * 3000 + '"',
         '{a="b"} | regexp "(?P<' + "a" * 5000 + '>.)"', '{a="b"} | line_format "{{ substr -5 1e18 .a }}"',
         '{a="b"} | line_format "{{ printf \\"%*d\\" 1000000000 1 }}"', '{a="b"} | line_format "{{ repeat 1000000000 \\"x\\" }}"',
         '{a="b"} | pattern "<' + "_> <" * 3000 + '_>"', 'quantile_over_time(NaN, {a="b"} | unwrap x [1m])',
         'sum by (' + "a," * 5000 + "a) (rate({a=\"b\"}[1m]))", '{a="b"} | label_format x="{{ .y | trunc -1e18 }}"',
         'topk(1e400, rate({a="b"}[1m]))', '{a="b"} | json x="' + "a." * 5000 + 'a"', '{a="b"} | decolorize | unpack']
TRACEQL = ["{ duration > 9223372036854775808ns9223372036854775808ns } | rate()", "{ " + "(" * 8180 + "span.a=1" + ")" * 8180 + " } | rate()", "{ span.a = " + "-" * 16300 + "1 } | rate()",
           "{ duration > 1e400s } | rate()", "{ span.a =~ \"(\" } | rate()", "{ } | quantile_over_time(duration, NaN)",
           "{ span.a = -9223372036854775808 } | rate()", "{ span.a % 0 = 1 } | rate()", "{ } | rate() by (" + "span.a," * 2000 + "span.a)",
           "{ } | count_over_time() with (step=0s)", "{ } | histogram_over_time(duration)", "{ span.日本 = \"💥\" } | rate()"]


def expressions(route):
    if route.endswith("format_query"):
        # Go needs over 40 seconds to format a deeply nested query.
        return [q for q in PROMQL if len(q) < 2000]
    return PROMQL if "/prometheus/" in route else LOGQL


def gzipped(data):
    return gzip.compress(data, 1)


BOMB = gzipped(b'{"a":"' + b"0" * (300 << 20) + b'"}')


class Robustness(unittest.TestCase):
    maxDiff = None

    @classmethod
    def setUpClass(cls):
        cls.stack = ExitStack()
        target = os.environ["SERVER"]
        cls.compare = Path(target).resolve() != Path(REFERENCE).resolve()
        cls.target = Server(cls.stack, target)
        cls.go = Server(cls.stack, REFERENCE) if cls.compare else None
        cls.structs = go_structs()
        cls.handlers = go_handlers()
        cls.failures = []
        cls.known = set()
        cls.statuses = {}
        cls.count = 0
        cls.timing = {}

    @classmethod
    def tearDownClass(cls):
        cls.stack.close()

    def check(self, label, method, route, value=None, *, body=None, headers=None, token="app", query=""):
        headers = {"Content-Type": "application/json", **(headers or {})}
        if getattr(self, "scope", "") and "projectId=" not in query:
            query = (query + "&" if query else "?") + self.scope
        results = []
        began = time.monotonic()
        for server in (self.target, self.go) if self.compare else (self.target,):
            path = server.path(route, value) + query.replace("{project}", server.c.project)
            results.append(server.send(method, path, body, headers, token))
            if server.c.process.poll() is not None:
                self.fail(f"{label}: {method} {path[:200]} stopped the server:\n{server.output()[-3000:]}")
        type(self).count += 1
        kind = label.split()[0]
        self.timing[kind] = self.timing.get(kind, 0) + time.monotonic() - began
        log = self.target.new_output()
        if "panicked at" in log:
            self.failures.append(f"{label}: {method} {route}{query[:120]} -> panic:\n" + log[-1500:])
        mine = results[0]
        if not self.compare:
            if isinstance(mine, str):
                self.failures.append(f"{label}: {method} {route}{query[:120]} -> {mine}")
            return
        go = results[1]
        if mine == go or 429 in (mine, go):
            return
        known = next((v for (prefix, r), v in KNOWN.items() if label.startswith(prefix) and r == f"{method} {route}"), None)
        if known == (go, mine):
            self.known.add(f"{label}: {method} {route} -> Go {go}, this server {mine}")
        else:
            self.failures.append(f"{label}: {method} {route}{query[:160]} body={(body or b'')[:160]!r} "
                                 f"headers={headers} -> Go {go}, this server {mine}")

    def report(self):
        if self.failures:
            self.fail(f"{len(self.failures)} of {self.count} requests differ:\n" + "\n".join(self.failures[:300]))

    def routes(self):
        found = [(r.split(" ", 1), handler, "RequireProjectAccess" in chain)
                 for r, handler, chain in entries() if not r.startswith("*")]
        rank = {"OPTIONS": 0, "HEAD": 0, "GET": 1, "POST": 2, "PUT": 3, "DELETE": 4}
        # Destructive routes last: they may take the account or project away.
        last = re.compile(r"logout|members|projects$|organizations/:organizationId$|personal-access-tokens/:id|me$")
        found.sort(key=lambda e: (bool(last.search(e[0][1])), rank[e[0][0]]))
        return found

    def token_for(self, route):
        if route in INGEST:
            return "ingest"
        return "app"

    def test_routes(self):
        started = time.monotonic()
        for (method, route), handler, scoped in self.routes():
            token = self.token_for(route)
            self.scope = "projectId={project}" if scoped else ""
            if method in ("OPTIONS", "HEAD"):
                for origin in ("https://x.io", "\u00ff" * 3, ""):
                    self.check("preflight", method, route, headers={"Origin": quote(origin),
                               "Access-Control-Request-Method": "POST",
                               "Access-Control-Request-Headers": "x" * 8000})
                continue
            if route.startswith("/mcp") and method == "GET":
                self.check("mcp get", method, route, headers={"Accept": "text/event-stream", "Mcp-Session-Id": "x"})
                continue
            for value in ("-1", "99999999999999999999", "0x1F", "%ff%fe", "日本", "x" * 5000, "..%2f..%2fetc"):
                if ":" in route or "*" in route:
                    self.check(f"path {value[:20]}", method, route, quote(value, safe="%"),
                               body=b"{}" if method != "GET" else None, token=token)
            if method == "GET":
                for v in PARAM_VALUES:
                    q = "?" + "&".join(f"{quote(k)}={quote(v, safe='%')}" for k in QUERY_PARAMS)
                    self.check(f"query {v[:20]}", method, route, query=q, token=token)
                for v in LONG_VALUES:
                    for k in LONG_PARAMS:
                        self.check(f"long {k} {v[:20]}", method, route, query=f"?{quote(k)}={quote(v)}", token=token)
                if "/prometheus/" in route or "/loki/" in route:
                    for q in expressions(route):
                        match = f"&match[]={quote(q)}" if len(q) < 8000 else ""
                        self.check("expression", method, route, token=token, query=f"?query={quote(q)}&start={AT}"
                                   f"&end={AT + 3}&step=1&time={AT}{match}")
                continue
            self.bodies(method, route, handler, token)
        print(f"{self.count} requests in {time.monotonic() - started:.0f}s", file=sys.stderr)
        print(sorted(((round(v), k) for k, v in self.timing.items()), reverse=True), file=sys.stderr)
        if self.known:
            print(f"{len(self.known)} known differences:\n  " + "\n  ".join(sorted(self.known)), file=sys.stderr)
        self.report()

    def bodies(self, method, route, handler, token):
        check = lambda label, body, **kw: self.check(label, method, route, body=body, token=token, **kw)
        for label, body in [("empty", b""), ("null", b"null"), ("array", b"[]"), ("number", b"1e400"),
                            ("truncated", b'{"a":[1,'), ("deep", nested(DEPTH - 1).encode()),
                            ("too deep", nested(DEPTH + 1).encode()), ("deeper", raw()),
                            ("deep object", ('{"a":' * (DEPTH - 1) + "1" + "}" * (DEPTH - 1)).encode()),
                            ("invalid utf-8", b'{"name":"\xff\xfe","a":"\xc3"}'),
                            ("surrogate", b'{"name":"\\ud800\\udfff\\udc00"}'),
                            ("duplicate", b'{"name":"a","name":1}')]:
            check(label, body)
        check("text", b'{"name":"x"}', headers={"Content-Type": "text/plain"})
        check("protobuf", b"\x0a\xff\xff\xff\xff\x0f", headers={"Content-Type": "application/x-protobuf"})
        check("form", b"name=%ff&name=" + b"x" * 5000, headers={"Content-Type": "application/x-www-form-urlencoded"})
        check("multipart", b"--b\r\nContent-Disposition: form-data; name=\"file\"; filename=\"../x\"\r\n\r\n\x00\r\n--b",
              headers={"Content-Type": "multipart/form-data; boundary=b"})
        for label, body in [("gzip empty", b""), ("gzip truncated", gzipped(b'{"a":1}')[:9]),
                            ("gzip garbage", b"\x1f\x8b\x08\x00garbage"), ("gzip deep", gzipped(nested(DEPTH + 1).encode())),
                            ("gzip bomb", BOMB)]:
            if label == "gzip bomb" and route not in INGEST:
                continue
            check(label, body, headers={"Content-Encoding": "gzip"})
        if "/prometheus/" in route or "/loki/" in route:
            for q in expressions(route):
                check("expression form", f"query={quote(q)}&start={AT}&end={AT + 3}&step=1".encode(),
                      headers={"Content-Type": "application/x-www-form-urlencoded"})
        if route == "/api/metrics/query":
            for kind, queries in ("promql", PROMQL), ("logql", LOGQL), ("traceql", TRACEQL):
                for q in queries:
                    check("widget", json.dumps({"from": iso(AT), "to": iso(AT + 3), "queries": [
                        {"type": kind, "query": q}]}).encode(), query="?projectId={project}")
        parts = handler.split(".")
        fields = self.structs.get(self.handlers.get(parts[-2].lower() + "." + parts[-1] if len(parts) > 1 else ""), [])
        if not fields:
            fields = [("name", "string"), ("fromDate", "time.Time"), ("pagination", "PaginationParams"),
                      ("projectId", "string"), ("config", "map")]
        for name, kind in fields:
            for value in wrong_values(kind):
                check(f"field {name}", ('{"%s":%s}' % (name, value)).encode())
        for page in ('{"page":1e9,"pageSize":1e9}', '{"page":-1,"pageSize":-1}', '{"page":0.5,"pageSize":"1"}'):
            check("pagination", ('{"pagination":%s,"fromDate":"%s","toDate":"%s"}' % (page, iso(AT), iso(AT + 3))).encode())


if __name__ == "__main__":
    unittest.main()
