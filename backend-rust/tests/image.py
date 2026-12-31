#!/usr/bin/env python3
"""Start a traceway-rust-experimental image and use it: python3 tests/image.py IMAGE STORAGE

Waits for the image's own health check, registers, sends spans and logs, reads them back, loads the
dashboard, then restarts the container on the same data. Needs only Docker and Python.
"""
import json
import secrets
import subprocess
import sys
import time
import urllib.error
import urllib.request


def docker(*args, check=True):
    p = subprocess.run(["docker", *args], capture_output=True, text=True)
    if check and p.returncode:
        raise RuntimeError(f"docker {' '.join(args)}\n{p.stdout}{p.stderr}")
    return p.stdout.strip()


image, storage = sys.argv[1:]
env = json.loads(docker("image", "inspect", "-f", "{{json .Config.Env}}", image))
blob_dir = "/app/storage" if storage == "pgch" else "/data/storage"
assert f"STORAGE_PATH={blob_dir}" in env, f"{storage} must reuse the Go image's {blob_dir} mount"
tag = f"traceway-image-test-{secrets.token_hex(4)}"
secret = secrets.token_hex(32)
base = ""


def call(path, body=None, token=None, raw=False):
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    data = None if body is None else json.dumps(body).encode()
    with urllib.request.urlopen(urllib.request.Request(base + path, data, headers), timeout=30) as r:
        out = r.read()
    return out if raw else json.loads(out)


def wait(what, probe, seconds=120):
    end = time.monotonic() + seconds
    while True:
        try:
            value = probe()
            if value:
                return value
        except (OSError, RuntimeError, ValueError, KeyError, IndexError) as e:
            value = e
        if time.monotonic() > end:
            raise RuntimeError(f"timed out waiting for {what}: {value!r}")
        time.sleep(0.5)


def healthy():
    global base
    state = json.loads(docker("inspect", "-f", "{{json .State}}", tag))
    if not state["Running"]:
        end = f"the server exited with {state['ExitCode']}"
        raise SystemExit(f"{end}\n{docker('logs', tag, check=False)}")
    port = docker("port", tag, "80/tcp").splitlines()[0].rsplit(":", 1)[1]
    base = f"http://127.0.0.1:{port}"
    with urllib.request.urlopen(base + "/health", timeout=5) as r:
        return r.status == 200


def check():
    env = ["-e", f"JWT_SECRET={secret}"]
    if storage == "pgch":
        docker("run", "-d", "--name", f"{tag}-pg", "--network", tag, "-e", "POSTGRES_PASSWORD=traceway",
               "-e", "POSTGRES_USER=traceway", "-e", "POSTGRES_DB=traceway", "postgres:17")
        docker("run", "-d", "--name", f"{tag}-ch", "--network", tag, "-e", "CLICKHOUSE_SKIP_USER_SETUP=1",
               "clickhouse/clickhouse-server:24.8-alpine")
        wait("PostgreSQL", lambda: docker("exec", f"{tag}-pg", "psql", "-h", "127.0.0.1", "-U", "traceway", "-c", "SELECT 1"))
        wait("ClickHouse", lambda: docker("exec", f"{tag}-ch", "clickhouse-client", "-q", "CREATE DATABASE IF NOT EXISTS traceway") == "")
        for pair in (f"POSTGRES_HOST={tag}-pg", "POSTGRES_USERNAME=traceway", "POSTGRES_PASSWORD=traceway",
                     "POSTGRES_DATABASE=traceway", "POSTGRES_SSLMODE=disable", f"CLICKHOUSE_SERVER={tag}-ch:9000",
                     "CLICKHOUSE_DATABASE=traceway", "CLICKHOUSE_USERNAME=default", "CLICKHOUSE_TLS=false"):
            env += ["-e", pair]
    docker("run", "-d", "--name", tag, "--network", tag, "-p", "127.0.0.1::80", "-v", f"{tag}:/data",
           "--health-interval", "2s", *env, image)
    wait("the server", healthy)
    wait("the image's health check", lambda: docker("inspect", "-f", "{{.State.Health.Status}}", tag) == "healthy")

    account = {"email": "owner@example.com", "password": secrets.token_urlsafe(18), "name": "Owner",
               "organizationName": "Labs", "timezone": "UTC", "projectName": "Orders", "framework": "opentelemetry"}
    session = call("/api/register", account)
    project = session["project"]["id"]
    ingest = session["project"]["token"]
    now = time.time_ns()
    resource = {"attributes": [{"key": "service.name", "value": {"stringValue": "orders"}}]}
    spans = [{"traceId": secrets.token_hex(16), "spanId": secrets.token_hex(8), "name": "GET /orders", "kind": 2,
              "startTimeUnixNano": str(now - 5_000_000), "endTimeUnixNano": str(now), "status": {},
              "attributes": [{"key": "http.request.method", "value": {"stringValue": "GET"}},
                             {"key": "http.route", "value": {"stringValue": "/orders"}},
                             {"key": "http.response.status_code", "value": {"intValue": "200"}}]} for _ in range(50)]
    call("/api/otel/v1/traces", {"resourceSpans": [{"resource": resource, "scopeSpans": [{"spans": spans}]}]}, ingest, raw=True)
    call("/api/otel/v1/logs", {"resourceLogs": [{"resource": resource, "scopeLogs": [{"logRecords": [
        {"timeUnixNano": str(now), "severityNumber": 9, "body": {"stringValue": "image test"}}]}]}]}, ingest, raw=True)

    def stored():
        token = call("/api/login", {"email": account["email"], "password": account["password"]})["token"]
        stamp = lambda s: time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(time.time() + s))
        window = {"fromDate": stamp(-3600), "toDate": stamp(60), "pagination": {"page": 1, "pageSize": 50}}
        endpoints = call(f"/api/endpoints/grouped?projectId={project}", window | {"orderBy": "count"}, token)["data"]
        logs = call(f"/api/logs?projectId={project}", window, token)["data"]
        return [e["count"] for e in endpoints] == [50] and [r["body"] for r in logs] == ["image test"]

    wait("the stored telemetry", stored, 30)
    page = call("/", raw=True)
    assert b"<html" in page and b"/_app/" in page, page[:200]

    docker("stop", "-t", "20", tag)
    code = docker("inspect", "-f", "{{.State.ExitCode}}", tag)
    # As PID 1 the signal it raises again is ignored, so it ends with 1, like Go. 137 is Docker's kill.
    assert code in ("1", "143"), f"exit code {code} after SIGTERM\n{docker('logs', tag, check=False)}"
    docker("start", tag)
    wait("the restarted server", healthy)
    wait("the telemetry after a restart", stored, 30)
    log = docker("logs", tag, check=False)
    assert "panicked" not in log, log


docker("network", "create", tag)
try:
    check()
    print(f"{image} ({storage}): ok")
except BaseException:
    log = subprocess.run(["docker", "logs", "--tail", "60", tag], capture_output=True, text=True)
    print(log.stdout + log.stderr)
    raise
finally:
    docker("rm", "-fv", tag, f"{tag}-pg", f"{tag}-ch", check=False)
    docker("volume", "rm", "-f", tag, check=False)
    docker("network", "rm", tag, check=False)
