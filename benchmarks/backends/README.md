# Go, Rust and Java servers side by side

Measures the three Traceway backends (`backend`, `backend-rust`, `backend-java`) with the same requests on the same capped hardware: throughput, latency, CPU per request and memory. The raw results of every run so far are in `results/`.

| File | |
| --- | --- |
| `loadgen/` | The load generator (Go): seeds rows, warms the server up, sends each workload, prints one JSON line per workload |
| `run.py` | Runs servers one after the other and adds CPU, memory and disk counters to those lines |
| `pair.py` | Runs two variants at the same time, half of the machine each, for differences too small for `run.py` |
| `servers.py`, `machine.py` | The Docker containers of a run; the counters of the machine and of a container |
| `images.sh` | Builds the image of a server from a commit, with a patch if wanted |
| `variants.json` | Servers that are an image with other settings: JVM options, another JDK |
| `report.py` | Tables of result files |
| `summary.py` | All results as one JSON document, with the commit of each server (`versions.json`) and what was tried (`experiments.json`) |
| `profile.py` | What a Java server's CPU time goes to, with async-profiler |
| `queries/` | Single queries outside the server: the endpoint list on ClickHouse, the log list on DuckDB |
| `java-tuned.patch` | The prototype called `java-tuned` in the results, against `e8697fc95`. `d9284cc14` brought it into `backend-java`, with cleaner code and a heap that grows |

## Running it

It needs Linux with cgroup v2, Docker, Go, Python 3, eight CPUs, 16 GB of memory and 30 GB of disk. A rented machine should have dedicated CPUs, and nothing else running on it.

```sh
(cd loadgen && go build -o loadgen .)
./images.sh go go origin/main
./images.sh rust rust origin/rewrite/rust
./images.sh java java origin/rewrite/java
./images.sh java-before java d9284cc14~1

./run.py --servers go,rust,java,java-before --storages sqlite --env SQLITE_CACHE_SIZE_MB=32 --out results/today.jsonl
./run.py --servers go,rust,java,java-before --storages duckdb --mem 2g --env DUCKDB_MEMORY_LIMIT=1GB --out results/today.jsonl
./run.py --servers go,rust,java,java-before --storages pgch --out results/today.jsonl
./report.py results/today.jsonl
```

`java-before` is the server without the tuning. `java-fixed-heap`, `java-serial`, `java-heap-1g` and `java-heap-2g` are `java` with other JVM options and need no image. The prototype of the results so far is `./images.sh java-tuned java e8697fc95 "sqlite duckdb pgch" java-tuned.patch`.

A round takes about two and a half minutes per server and storage. A run that was stopped continues where it was when it is started again with the same `--out`.

Servers of another size are a matter of `--cpus` and `--mem`. Java uses more memory only with a larger heap, and with one CPU its compiler and garbage collector share it with the requests:

```sh
./run.py --servers go,rust,java,java-heap-1g,java-serial --storages sqlite --cpus 1 --mem 2g --env SQLITE_CACHE_SIZE_MB=32 --out results/1-cpu-2g.jsonl
./run.py --servers go,rust,java,java-heap-2g --storages sqlite --cpus 1 --mem 4g --env SQLITE_CACHE_SIZE_MB=32 --out results/1-cpu-4g.jsonl
```

JVM options are compared in pairs, since they change less than two runs differ:

```sh
./pair.py --storage duckdb --phases "ingest logs, 4096" --servers java,java-fixed-heap,java-serial
```

Another JDK goes into `jvm/<name>`, async-profiler into `jvm/async-profiler`.

## Method

**Hardware of a run.** The server gets 2 CPUs and 1 GB of memory without swap; with DuckDB 2 GB, of which DuckDB may use 1 GB. PostgreSQL 17 (1 GB) and ClickHouse 24.8 (3 GB) run on two other CPUs, the load generator on the remaining four, so none of them takes CPU time from the server. All of it is on one machine, an 8-core virtual server with 16 GB, over loopback.

**Data.** Every run starts with new, empty databases. The load generator registers an account and stores 100,000 log records, 50,000 spans and 50,000 metric points through the server itself, over OTLP.

**Workloads.** Reads use 8 connections, small uploads 16, large uploads 4. Each sends the next request as soon as the last one is answered:

| Workload | Request |
| --- | --- |
| Project list | `GET /api/projects`: a tiny answer from the main database, so mostly the cost of the HTTP server, sign-in and JSON |
| Latest 50 logs | `POST /api/logs`: count the matching rows and read a page of 50 |
| Endpoint percentiles | `POST /api/endpoints/grouped`: p50, p95 and p99 of each endpoint |
| Metric chart | `POST /api/metrics/query`: one metric over time |
| Upload 100 logs, spans, metrics | OTLP requests of 100 records |
| Upload 4,096 logs | OTLP requests of 4,096 records |

Before them comes a steady load of 60 requests a second (30 in runs before 25 December, 19:00 UTC), three uploads to one read. It does not show the limit but the latency below it. Requests that are not sent on time still count from when they were due.

**Warm-up.** 28 seconds over all workloads before the first measurement, so the JVM has compiled the code. GraalVM needed 45.

**Order.** Servers take turns, and every other round runs them in reverse, so a machine that gets slower hits all of them. Results are medians of 3 or 4 rounds.

**Disturbances.** The machine is not empty. A run starts once other programs have used less than 1.2 cores for 12 seconds and 7 GB of memory are free. A measurement during which they used more than 2 cores, or during which more than 2,000 pages were swapped, is recorded but left out of the medians. Tables say how many rounds are left.

**Counters.** CPU time and memory come from the cgroup of the container, five samples a second. Memory is anonymous memory, without the page cache: "idle" after the start, "peak" the highest of the whole run. CPU per request is the CPU time of the server alone, without PostgreSQL and ClickHouse.

**Limits.**

- Uploads to SQLite wait for the disk, and its speed changed by a factor of two between sessions. Compare them within one result file only.
- Differences below 10% are within what two sessions of the same server differ by.
- The Go server is the same code in all runs. From 24 to 25 December, 12:30 UTC it ran in the same sessions as Java; the runs of the evening of 25 December are without it.
- There is one client machine, and its connections stay open. Nothing here says how the servers behave with thousands of connections.

## Results

| File in `results/` | Servers | Setting |
| --- | --- | --- |
| `2026-12-24-first` | Go, first Java | SQLite default cache; DuckDB 1 GB with a limit of 500 MB |
| `2026-12-24-duckdb-memory` | Go, first Java | DuckDB with less, more and no limit: why its container has 2 GB since |
| `2026-12-24-first-rust` | first Rust, one control round of Go and Java | as `first` |
| `2026-12-24-rust-503` | first Rust | Log uploads to ClickHouse only, after one round had answered 362 of them with 503. It did not happen again |
| `2026-12-24-idiomatic` | first and idiomatic Java | Many disturbed rounds |
| `2026-12-25-spring` | Go, idiomatic Java, Spring | |
| `2026-12-25-threads` | Go, Java with more carrier threads and, in later rounds, with the SQLite queue | |
| `2026-12-25-sqlite-queue`, `-sqlite-cache` | Go, Java with the queue | SQLite default cache, then 32 MB, which all later runs have |
| `2026-12-25-rust-prepared` | Rust with prepared statements, Java | |
| `2026-12-25-tuned` | latest Rust, Java, tuned Java | |
| `2026-12-25-sqlite-heap` | Java with five heap settings | Uploads only |
| `2026-12-25-java-profiles.json` | Java | Shares of the CPU time in seven profiles by `profile.py` |
| `2026-12-25-jvm-pairs` | Java drafts and JVM settings | `pair.py`. The drafts are steps on the way to `java-tuned.patch`: 1 has the statement, log list and upload changes, 2 is the finished code on the image's JVM options |
| `2026-12-26-sqlite-one-session` | Go, Rust (`rust2`), Java before the tuning, the tuned prototype | All four in one session. 44 of 108 measurements were disturbed. The prototype, whose heap has 512 MB from the start, took half as many small uploads as Java before it and answered 388 requests of the steady load with 503; Go did so with 114 |
