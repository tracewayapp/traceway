"""Closed-loop ingest against disposable local instances, with readback after every step."""
import argparse
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
from http.client import HTTPConnection, HTTPException
import json
import math
import os
from pathlib import Path
import secrets
import sqlite3
import subprocess
from urllib.parse import urlparse
import tempfile
import threading
import time

from server import AT, iso, logs, serve


def wave(c, width, count, template, offset):
    barrier = threading.Barrier(width + 1, timeout=30)
    def worker(slot):
        outcomes = []
        conn = HTTPConnection("127.0.0.1", c.conn.port, timeout=20)
        headers = {"Authorization": "Bearer " + c.ingest, "Content-Type": "application/json"}
        try:
            barrier.wait()
            for index in range(slot, count, width):
                batch = offset + index
                data = template.replace(b"Order ", f"{batch:08d}/".encode())
                start = time.monotonic()
                retry = False
                try:
                    conn.request("POST", "/api/otel/v1/logs", data, headers)
                    response = conn.getresponse()
                    status = str(response.status)
                    retry = bool(response.getheader("Retry-After"))
                    raw = response.read()
                    if status == "200" and (json.loads(raw or b"{}").get("partialSuccess")
                                             or response.getheader("X-Traceway-Discarded")):
                        status = "partial"
                except (OSError, HTTPException, ValueError) as exc:
                    status = type(exc).__name__
                    conn.close()
                outcomes.append((batch, status, (time.monotonic()-start)*1000, retry))
        finally:
            conn.close()
        return outcomes

    with ThreadPoolExecutor(max_workers=width) as pool:
        futures = [pool.submit(worker, i) for i in range(width)]
        start = time.monotonic()
        barrier.wait()
        outcomes = [item for f in futures for item in f.result()]
        elapsed = time.monotonic() - start
    return outcomes, elapsed


def verify(c, accepted, batch_size):
    # Poll the public API so async flushes have a bounded opportunity to finish.
    expected = len(accepted) * batch_size
    read_start = time.monotonic()
    deadline = read_start + 15
    while True:
        actual = c.query(toDate=iso(AT + batch_size), pagination={"page":1,"pageSize":1})["pagination"]["total"]
        if actual >= expected or time.monotonic() >= deadline:
            break
        time.sleep(.25)
    result = dict(expected=expected, observed=actual, read_ms=round((time.monotonic()-read_start)*1000,1))
    path = c.directory / "traceway_telemetry.db"
    if path.exists():
        with closing(sqlite3.connect(path.as_uri()+"?mode=ro", uri=True)) as db:
            remaining = set(accepted)
            invalid = 0
            for key, n, unique in db.execute("""SELECT substr(body,1,8), count(*), count(DISTINCT body)
                   FROM log_records WHERE project_id=? GROUP BY 1""", (c.project,)):
                if int(key) not in remaining or n != batch_size or unique != n:
                    invalid += 1
                remaining.discard(int(key))
            result["bad_batches"] = invalid + len(remaining)
    return result


def audit(directory, env, accepted, batch_size):
    # The embedded server has to release its DuckDB file before a second process can open it.
    query = "SELECT substr(body,1,8),count(*),count(DISTINCT body) FROM log_records GROUP BY 1"
    if env.get("DB_TYPE") == "postgres":
        endpoint = urlparse(env["CLICKHOUSE_HTTP_URL"])
        with closing(HTTPConnection(endpoint.hostname, endpoint.port, timeout=60)) as conn:
            conn.request("POST", "/", query.replace("count(DISTINCT body)", "uniqExact(body)")+" FORMAT CSV",
                         headers={"X-ClickHouse-User":env["CLICKHOUSE_USERNAME"],
                                  "X-ClickHouse-Key":env["CLICKHOUSE_PASSWORD"],
                                  "X-ClickHouse-Database":env["CLICKHOUSE_DATABASE"]})
            response = conn.getresponse()
            if response.status != 200:
                raise RuntimeError(f"ClickHouse audit failed, status {response.status}")
            output = response.read().decode()
    elif (directory/"traceway_telemetry.duckdb").exists():
        output = subprocess.check_output(["duckdb", "-readonly", "-csv", "-noheader",
            str(directory/"traceway_telemetry.duckdb"), "-c", query], text=True)
    else:
        return None  # SQLite already verifies each step.
    seen, invalid = set(), 0
    for line in output.splitlines():
        key, count, distinct = line.split(",")
        index = int(key.strip('"'))
        if index in seen or int(count) != batch_size or int(distinct) != batch_size:
            invalid += 1
        seen.add(index)
    return dict(missing=len(accepted-seen), unconfirmed=len(seen-accepted), malformed=invalid)


def run(args, settings=None):
    template = json.dumps(logs(args.batch), separators=(",",":")).encode()
    env = dict(settings or {})
    if args.prefetch_mb is not None:
        env.update(INGEST_PREFETCH_BUDGET_MB=str(args.prefetch_mb))
    if args.slots:
        env.update(INGEST_MAX_CONCURRENT=str(args.slots), INGEST_ADMISSION_WAIT_SECONDS="0")
    accepted, offset = set(), 0
    failed = False
    with tempfile.TemporaryDirectory() as d:
        with serve(os.environ["SERVER"], Path(d), secrets.token_hex(32), settings=env) as c:
            c.conn.close()
            c.conn.timeout = 60
            c.register()
            for width in args.clients:
                responses, seconds = wave(c, width, args.requests, template, offset)
                offset += args.requests
                successful = [(key, ms) for key, status, ms, _ in responses if status=="200"]
                accepted.update(key for key, _ in successful)
                samples = sorted(ms for _, ms in successful)
                def percentile(p):
                    return round(samples[math.ceil(p * len(samples)) - 1], 2) if samples else None
                info = verify(c, accepted, args.batch)
                statuses = Counter(r[1] for r in responses)
                missing_retry = sum(status=="503" and not retry for _,status,_,retry in responses)
                hwm = next(int(line.split()[1]) for line in Path(f"/proc/{c.pid}/status").read_text().splitlines()
                           if line.startswith("VmHWM:"))
                print(json.dumps(dict(clients=width, batch=args.batch, statuses=statuses,
                      rows_s=round(len(successful)*args.batch/seconds), seconds=round(seconds,3),
                      p50_ms=percentile(.5), p95_ms=percentile(.95), p99_ms=percentile(.99),
                      max_rss_mib=round(hwm/1024,1), missing_retry=missing_retry, **info)), flush=True)
                failed |= args.require_all and len(successful) != args.requests
                failed |= (info["observed"] != info["expected"] or info.get("bad_batches",0) > 0
                           or missing_retry > 0 or bool(set(statuses)-{"200","503"}) or not successful)
        if args.audit:
            counts = audit(Path(d), env, accepted, args.batch)
            if counts is not None:
                print(json.dumps({"audit":counts}), flush=True)
                failed |= any(counts.values())
    if failed:
        raise SystemExit("Failed readback, unexpected responses, or missing retry hints")


def options():
    p = argparse.ArgumentParser()
    p.add_argument("--clients", type=int, nargs="+", default=[1,4,16,32,64])
    p.add_argument("--requests", type=int, default=256)
    p.add_argument("--batch", type=int, default=512)
    p.add_argument("--require-all", action="store_true", help="Treat even retryable overload as a failure")
    p.add_argument("--audit", action="store_true", help="Check batch identities after shutdown on DuckDB and ClickHouse")
    p.add_argument("--prefetch-mb", type=int, help="Override the server's aggregate body prefetch budget")
    p.add_argument("--slots", type=int, help="Override ingest capacity with no queue wait")
    args = p.parse_args()
    if not (1 <= min(args.clients) <= max(args.clients) <= args.requests and args.batch > 0):
        p.error("use positive batch sizes and 1 <= clients <= requests")
    return args


if __name__ == "__main__":
    run(options())
