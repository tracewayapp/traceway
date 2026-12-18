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
(cd ../backend && go build -ldflags="-s -w" -o ../backend-rust/traceway-go ./cmd/traceway)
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

## Initial Rust measurements

Rust 1.100.1, Cargo release builds, same machine and harness. The Rust CLI measurements used the Rust server. The values include fewer features than the reference, particularly background jobs, event processing, instrumentation, and middleware. Do not extrapolate the differences to the complete backend or attribute them entirely to the language.

| Request | Rust median | Rust p95 | Rust req/s |
|---|---:|---:|---:|
| List projects | 70.9 | 98.8 | 13524.1 |
| Preferences | 74.0 | 113.0 | 12295.1 |
| Ingest 64 logs | 662.3 | 1013.9 | 1416.5 |
| Latest 50 logs | 911.0 | 973.1 | 1079.7 |
| Log histogram | 2524.3 | 2595.6 | 394.9 |
| Average metric | 91.3 | 109.6 | 10671.3 |

| Command | Rust median | Rust p95 |
|---|---:|---:|
| version | 563.5 | 1561.0 |
| projects list | 867.2 | 1202.6 |
| logs query --fields body | 982.0 | 1093.5 |

```sh
cargo build --locked --release
export SERVER=./target/release/traceway-rust CLI=./target/release/traceway WRITE_CLI=./target/release/traceway-write
for i in 1 2 3; do python3 tests/bench.py; python3 tests/cli.py --bench; done
```

## Traces

`python3 tests/traces.py --bench` sends the same five-span batch 55 times and then searches the four distinct accepted spans 55 times. With five warmups discarded and the median of three runs, Go median/p95 in microseconds were 974.0/1624.4 for ingestion and 2969.0/3154.7 for search. This measures repeated IDs, not unique-trace throughput.

The same Rust runs measured 209.4/302.8 µs for ingestion and 1158.0/1213.5 µs for search. The Rust path omits background processing, including notification evaluation.

## Issue grouping

`python3 tests/issues.py --bench` starts with one six-log batch, repeats it 55 times and then runs 55 searches over the resulting 224 issue rows. After excluding five warmups each, the median of three Go runs gave median/p95 of 684.2/807.8 µs per upload and 924.3/1024.0 µs per search.

The equivalent Rust runs measured 229.5/298.3 µs per upload and 345.4/428.9 µs per search. These records have plain-text stacks and require no symbolication.

## Personal access token reads

`python3 tests/tokens.py --bench` creates a read token, performs ten warmups and measures 100 sequential project lists with that token. The median of three Go runs was 214.4 µs at the median and 248.8 µs at p95.

The same Rust measurement gave 95.3 µs at the median and 132.7 µs at p95.

## Device consent

`python3 tests/device.py --bench` measures a pending-code lookup with one organization and one project. After ten warmups and 100 requests per run the median of three Go runs was 189.6 µs at the median and 222.8 µs at p95. This excludes polling delays and user interaction.

The same Rust measurement gave 75.9 µs at the median and 107.9 µs at p95.

## Archive and restore

`python3 tests/archive.py --bench` measures a pair of HTTP requests to archive and restore one group with a dashboard session. Five warmups and 50 pairs per run. Go median/p95 across three runs was 439.5/555.4 µs per pair.

Rust median/p95 across three runs was 177.3/241.8 µs per pair.

## Stored span

`python3 tests/traces.py --raw-bench` reads the root span of the mixed trace as a protobuf export, with ten warmups and 100 requests per process. Go median/p95 across three runs was 188.9/259.5 µs.

Rust median/p95 across three runs was 149.3/183.0 µs.

## Organization members

`python3 tests/members.py --bench` lists two members as an owner. Ten warmups and 100 requests per process. Go median/p95 across three runs was 169.9/210.2 µs.

Rust median/p95 across three runs was 68.8/82.5 µs.

## Paired rerun after membership changes

At `d7abee6dc` I repeated the HTTP and CLI workloads above in three alternating Go and Rust passes, with a new instance and matching CLI for each. Median of the per-run median and p95 in microseconds. The smaller feature set and disabled background work still apply. The log upload contains ordinary records without issue events.

| Workload | Go median | Go p95 | Rust median | Rust p95 |
|---|---:|---:|---:|---:|
| List projects | 177.3 | 223.3 | 70.7 | 88.1 |
| Preferences | 143.0 | 187.1 | 66.7 | 81.9 |
| Ingest 64 logs | 3067.8 | 3372.2 | 698.9 | 1104.2 |
| Latest 50 logs | 1702.2 | 1998.8 | 923.1 | 993.2 |
| Log histogram | 11044.3 | 12513.3 | 2499.4 | 2529.2 |
| Average metric | 276.1 | 324.4 | 105.4 | 147.2 |
| CLI version | 1858.5 | 2903.5 | 551.3 | 1578.7 |
| CLI projects list | 2350.9 | 2570.8 | 872.2 | 966.0 |
| CLI logs query --fields body | 2710.5 | 3849.2 | 1002.6 | 1075.3 |

## Legacy clients

`python3 tests/native.py --bench` submits the gzip fixture, discards ten warmups and measures 100 mixed reports per run. It verifies all 110 task rows through the grouped API. Three Go runs gave median/p95 of 845.2/1363.8 µs per request.

With the admission gate and matching SQLite cache settings, three Rust runs gave 265.5/383.1 µs. Both measurements use the median of three per-run statistics. These measurements omit recording uploads.

## Query language smoke benchmark

With three points and three log lines, the two range queries in tests/queries.py --bench took 160.4/238.3 µs (PromQL) and 329.2/380.4 µs (LogQL) in Rust. The Go LogQL branch gave 350.5/486.0 and 314.7/416.8 µs respectively. One run each, median/p95 after ten warmups. This exercises the HTTP, parsing, read and response paths with very small inputs. It does not measure large selectors.

The Rust source map fixture verified all 110 grouped reports at 186.9/241.0 µs median/p95 using the same ten warmups and tiny fixture as Go.

Listing one paused monitor in Rust took 91.2/112.3 µs median/p95 using tests/monitors.py --bench. Probe execution and delivery run in separate background threads.

The Rust offline channels validate invocation measured 606.9/768.9 µs median/p95 after ten warmups with 100 fresh CLI processes reading the same document from stdin. Concurrent load varied between the Go and Rust CLI runs.

See [concurrent ingest and overload](LOAD.md) for all three storage configurations, response counts, readback and memory use.

## Verification on December 12–13, 2026

The latency samples above are from development builds. The [load report](LOAD.md) records each subsequent burst separately. The last retry experiment used the Linux x86-64 package from `411a88c14a9c`. Both CLI executables, the runner and the default server were byte-identical to the binaries used by the final Cargo check. The DuckDB and PostgreSQL plus ClickHouse suites used their respective packaged servers directly. Extracting the archive into a fresh directory and checking SHA256SUMS verified all six binaries, the revision and the license.

The reference runs at `f11723ebc` passed 51 Go backend packages for dual SQLite, 48 for DuckDB and 49 for PostgreSQL with ClickHouse, plus 14 packages for each CLI edition and the separate CLI contract module. These counts include packages with passing tests. The suites share cases across configurations.

The successful CLI workflow suite ran with the Go CLI against Go and Rust, then with the Rust CLI against Go and Rust. All four combinations exercised 64 read commands and 116 commands in the write edition. The write edition includes shared commands. These counts exclude help and completion. The checks include isolated setup files, local approval, role checks and selected readbacks. No external provider accounts were used.

Each of the three configurations also ran 396 paired PromQL requests against its matching Go server. All 1,188 pairs agreed on the fields measured by `tests/prom_compare.py`. The [behavior catalog](BEHAVIOR.md) describes the tolerances, excluded fields and LogQL reference.

The last full run logged 372 Python test executions in the SQLite and CLI suite, 122 in the DuckDB suite and 105 in the PostgreSQL plus ClickHouse suite. These 599 executions include shared tests, repetitions against Go, and cross-runtime restarts. All passed. Six Rust unit tests and 38 top-level tests from the original CLI contract module also passed. Direct requests succeeded on both SQLite servers for 290 of 290 registered controller routes. The CLI comparison found no differences for the 180 command paths and 48 read-only refusals. The MCP comparison found no differences across 141 tool schemas and 952 invalid invocations.

The expanded positive CLI suite, the four additional alert restart combinations for DuckDB and PostgreSQL with ClickHouse, and the backdated silence cases were checked separately as the full run proceeded. They passed and are now included in the scripts. The counts above describe the recorded run and will change when rerunning those scripts. The overload experiments have separate pass criteria and results in LOAD.md.
