# HTTP baseline

Measured on Linux x86_64, Hygon Dhyana VM with 8 visible CPUs. The SQLite databases were on tmpfs. The reference was Go 1.27.5 at f11723ebc built with -ldflags="-s -w". Each of three processes gets a new directory and one registration outside the timed section. One Python client over a persistent loopback connection runs 10 warmups then 100 timed requests for each row in order. The client includes HTTP and JSON response decoding. Ingest reuses pre-encoded JSON. Reads see 7,040 logs, checked before measuring. The metric query reads three points.

Each column reports the median of the three runs. Latencies are microseconds. The p95 is the 95th sorted sample out of 100. Requests per second are the reciprocal of mean latency per run. These figures characterize this single-client workload only. They do not measure disk durability, concurrent saturation or the cost of the full platform.

| Request | Go median | Go p95 | Go req/s |
|---|---:|---:|---:|
| List projects | 180.6 | 212.2 | 5483.4 |
| Preferences | 148.4 | 231.5 | 6074.8 |
| Ingest 64 logs | 3058.6 | 3342.9 | 329.0 |
| Latest 50 logs | 1730.5 | 1968.8 | 569.8 |
| Log histogram | 10963.2 | 11835.4 | 90.5 |
| Average metric | 251.6 | 313.7 | 3855.4 |

Run from this directory, with TMPDIR pointing at a writable tmpfs for comparable storage.

```sh
(cd ../backend && go build -ldflags="-s -w" -o ../rust/traceway-go ./cmd/traceway)
export SERVER=./traceway-go
python3 tests/contract.py
for i in 1 2 3; do python3 tests/bench.py; done
```

## CLI baseline

Each CLI call includes process start and JSON parsing. Three passes against the Go server, each with a fresh account and four logs. Discard three warmups per command and time 30 executions. Median of each statistic across passes, in microseconds.

| Command | Go median | Go p95 |
|---|---:|---:|
| version | 1873.5 | 2930.3 |
| projects list | 2389.1 | 3380.5 |
| logs query --fields body | 2898.2 | 3871.9 |

```sh
(cd ../cli && go build -ldflags="-s -w" -o bin/traceway ./cmd/traceway && go build -tags write -ldflags="-s -w" -o bin/traceway-write ./cmd/traceway)
export CLI=../cli/bin/traceway WRITE_CLI=../cli/bin/traceway-write
python3 tests/cli.py
for i in 1 2 3; do python3 tests/cli.py --bench; done
```
