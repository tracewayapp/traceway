"""One persistent HTTP connection. Time complete requests including response decoding."""
import json
import statistics
import time
from server import fresh, logs, metrics, WINDOW

N = 100
WARMUP = 10


def measure(name, fn):
    for _ in range(WARMUP):
        fn()
    samples = []
    for _ in range(N):
        start = time.perf_counter_ns()
        fn()
        samples.append((time.perf_counter_ns() - start) / 1000)
    print(f"{name:20} {statistics.median(samples):9.1f} {sorted(samples)[94]:9.1f} {1e6/statistics.mean(samples):9.1f}")


with fresh() as c:
    c.register()
    batch = json.dumps(logs(64)).encode()
    c.call("POST", "otel/v1/metrics", metrics(), token=c.ingest)
    print("workload              median_us    p95_us     req/s")
    measure("projects", lambda: c.call("GET", "projects"))
    measure("preferences", lambda: c.call("GET", "me/preferences"))
    measure("64 logs", lambda: c.call("POST", "otel/v1/logs", batch, token=c.ingest))
    total = c.query()["pagination"]["total"]
    if total != (N+WARMUP)*64:
        raise AssertionError(f"lost logs: read {total}")
    measure("50 latest logs", lambda: c.query())
    measure("log histogram", lambda: c.call("POST", "logs/histogram", WINDOW, scoped=True))
    measure("metric average", lambda: c.call("POST", "metrics/query", {
        "from":WINDOW["fromDate"], "to":WINDOW["toDate"], "queries":[{"name":"temp"}]
    }, scoped=True))
