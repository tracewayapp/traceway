# HTTP baseline

Measured on Linux x86_64, Hygon Dhyana VM with 8 visible CPUs. The SQLite databases were on tmpfs. The reference was Go 1.27.5 at c0f5c3392 built with -ldflags="-s -w". Each of three processes gets a new directory and one registration outside the timed section. One Python client over a persistent loopback connection runs 10 warmups then 100 timed requests for each row in order. The client includes HTTP and JSON response decoding. Ingest reuses pre-encoded JSON. Reads see 7,040 logs, checked before measuring. The metric query reads three points.

Each column reports the median of the three runs. Latencies are microseconds. The p95 is the 95th sorted sample out of 100. Requests per second are the reciprocal of mean latency per run. These figures characterize this single-client workload only. They do not measure disk durability, concurrent saturation or the cost of the full platform.

| Request | Go median | Go p95 | Go req/s |
|---|---:|---:|---:|
| List projects | 175.4 | 212.3 | 5534.8 |
| Preferences | 135.2 | 172.1 | 6944.9 |
| Ingest 64 logs | 3059.3 | 3810.3 | 322.7 |
| Latest 50 logs | 1677.5 | 1901.2 | 587.5 |
| Log histogram | 10793.7 | 11719.0 | 91.2 |
| Average metric | 249.1 | 302.4 | 3895.0 |

Run from this directory, with TMPDIR pointing at a writable tmpfs for comparable storage.

```sh
(cd ../backend && go build -ldflags="-s -w" -o ../rust/traceway-go ./cmd/traceway)
export SERVER=./traceway-go
python3 tests/contract.py
for i in 1 2 3; do python3 tests/bench.py; done
```
