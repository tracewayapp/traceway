"""Run an unmodified standalone binary against disposable SQLite databases."""
from contextlib import contextmanager
from datetime import datetime, timezone
from http.client import HTTPConnection
import json
import os
from pathlib import Path
import secrets
import socket
import subprocess
import tempfile
import time
import sys
import re
import urllib.request

import branch_log  # noqa: F401

REGISTRATION = dict(email="owner@example.com", password="testing-123", name="Owner",
                    organizationName="Labs", timezone="UTC", projectName="Orders",
                    framework="opentelemetry")
TRACE = "1234567890abcdef1234567890abcdef"
# Go's ClickHouse repositories return an empty list as a nil slice: JSON null.
CLICKHOUSE = json.loads(os.getenv("TEST_DATABASES", "{}")).get("DB_TYPE") == "postgres"
EMPTY = None if CLICKHOUSE else []
# Tests that open traceway_telemetry.db themselves; tests/duckdb.sh and the external stores set these.
SQLITE_TELEMETRY = (os.getenv("TEST_TELEMETRY", "sqlite") == "sqlite"
                    and json.loads(os.getenv("TEST_DATABASES", "{}")).get("DB_TYPE") != "postgres")
AT = int(time.time()) - 600


def iso(t):
    return datetime.fromtimestamp(t, timezone.utc).isoformat().replace("+00:00", "Z")


WINDOW = dict(fromDate=iso(AT - 60), toDate=iso(AT + 180))
PAGE = dict(pagination=dict(page=1, pageSize=50))


def logs(n):
    rows = [dict(timeUnixNano=str((AT + i) * 10**9), severityNumber=9 if i % 2 else 17,
                 body=dict(stringValue=f"Order {i}"), traceId=TRACE, spanId=TRACE[:16],
                 attributes=[dict(key="region", value=dict(stringValue="South")),
                             dict(key="ms", value=dict(intValue=str(i)))]) for i in range(n)]
    return dict(resourceLogs=[dict(resource=dict(attributes=[
        dict(key="service.name", value=dict(stringValue="orders"))]),
        scopeLogs=[dict(scope=dict(name="checkout"), logRecords=rows)])])


def clickhouse(sql):
    """Runs a statement on the case's own ClickHouse."""
    settings = json.loads(os.environ["TEST_DATABASES"])
    request = urllib.request.Request(settings["CLICKHOUSE_HTTP_URL"] + "/?database=" + settings["CLICKHOUSE_DATABASE"],
        sql.encode(), {"X-ClickHouse-User": settings["CLICKHOUSE_USERNAME"], "X-ClickHouse-Key": settings["CLICKHOUSE_PASSWORD"]})
    with urllib.request.urlopen(request) as answer:
        return answer.read().decode()


class Client:
    def __init__(self, port):
        self.conn = HTTPConnection("127.0.0.1", port, timeout=10)
        self.token = ""
        self.project = ""

    def call(self, method, path, body=None, *, status=200, token=None, scoped=False, headers=None):
        auth = self.token if token is None else token
        if scoped:
            path += ("&" if "?" in path else "?") + "projectId=" + self.project
        h = {"Content-Type": "application/json", **(headers or {})}
        if auth:
            h["Authorization"] = "Bearer " + auth
        if body is not None and not isinstance(body, bytes):
            body = json.dumps(body).encode()
        self.conn.request(method, "/api/" + path, body, h)
        r = self.conn.getresponse()
        raw = r.read()
        self.last_headers = r.headers
        if r.status != status:
            raise AssertionError(f"{method} {path}: expected {status}, got {r.status} {raw[:300]!r}")
        if (report := os.getenv("TEST_ROUTE_FILE")) and 200 <= status < 300:
            with open(report, "a") as out:
                print(method, "/" + path.split("?", 1)[0], file=out)
        if (filename := os.getenv("TEST_EVIDENCE_FILE")) and 200 <= status < 300:
            from route_catalog import entries
            if not hasattr(Client, "patterns"):
                Client.patterns = [(r, re.compile(re.sub(r":\w+", "[^/]+",r)))
                    for r,_,_ in sorted(entries(),key=lambda e:e[0].count(":")) if " /api/" in r]
            for template, pattern in Client.patterns:
                if pattern.fullmatch(method+" /api/"+path.split("?",1)[0]):
                    with open(filename,"a") as out:
                        print(template,status,Path(sys.argv[0]).name,file=out)
                    break
        if raw and "application/json" in r.getheader("Content-Type", ""):
            return json.loads(raw)
        return raw

    def register(self, **overrides):
        bundle = self.call("POST", "register", {**REGISTRATION, **overrides}, status=201)
        self.token = bundle["token"]
        self.project = bundle["project"]["id"]
        self.ingest = bundle["project"]["token"]
        return bundle

    def query(self, **kw):
        return self.call("POST", "logs", {**WINDOW, **PAGE, **kw}, scoped=True)


def free_port():
    """A port below those the system gives out (from 32768), so that nothing takes it before its server does."""
    while True:
        port = 10000+secrets.randbelow(20000)
        with socket.socket() as sock:
            try:
                sock.bind(("127.0.0.1", port))
                return port
            except OSError:
                pass


@contextmanager
def serve(binary, directory, secret, *, settings=None):
    port = free_port()
    env = dict(PATH=os.environ["PATH"], LD_LIBRARY_PATH=os.getenv("LD_LIBRARY_PATH"), PORTS=str(port), JWT_SECRET=secret,
               APP_BASE_URL=f"http://127.0.0.1:{port}", SQLITE_PATH=str(directory / "traceway.db"))
    env.update(json.loads(os.getenv("TEST_DATABASES", "{}")))
    env.update(settings or {})
    env = {k:v for k,v in env.items() if v is not None}
    env["PORTS"] = env["PORTS"].replace("{port}",str(port))
    if "MONITORING_TRACEWAY_URL" in env:
        env["MONITORING_TRACEWAY_URL"]=env["MONITORING_TRACEWAY_URL"].replace("{port}",str(port))
    with tempfile.TemporaryFile() as output:
        p = subprocess.Popen([str(Path(binary).resolve())], env=env, cwd=directory,
                             stdout=output, stderr=subprocess.STDOUT)
        c = Client(port)
        c.directory = directory
        c.pid = p.pid
        c.process = p
        c.output = output
        try:
            for _ in range(2400 if env.get("DB_TYPE")=="postgres" else 300):
                if p.poll() is not None:
                    output.seek(0)
                    raise RuntimeError(output.read()[-1500:])
                try:
                    c.call("GET", "has-organizations", status=404 if env.get("CLOUD_MODE") == "true" else 200)
                    break
                # The Rust server takes its port before it migrates, so an early request can also wait too long.
                except (ConnectionError, TimeoutError):
                    c.conn.close()
                    time.sleep(.05)
            else:
                raise TimeoutError("backend did not start")
            yield c
        finally:
            if os.getenv("SHOW_TEST_LOGS"):
                output.seek(0)
                print(output.read()[-1800:])
            c.conn.close()
            if p.poll() is None:
                p.terminate()
                try:
                    p.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    p.kill()
                    p.wait()


@contextmanager
def fresh(**settings):
    with tempfile.TemporaryDirectory() as d:
        with serve(os.environ["SERVER"], Path(d), secrets.token_hex(32), settings=settings) as c:
            yield c


def metrics():
    points = [dict(timeUnixNano=str((AT+i)*10**9), asDouble=i,
                   attributes=[dict(key="room", value=dict(stringValue="A"))]) for i in range(3)]
    metric = dict(name="temp", unit="C", description="test", gauge=dict(dataPoints=points))
    return dict(resourceMetrics=[dict(resource=logs(1)["resourceLogs"][0]["resource"],
                                      scopeMetrics=[dict(metrics=[metric])])])
