# Concurrent ingest and overload

These are single runs on a shared Linux host with eight logical CPUs and 16 GiB RAM. Other builds and services were active. The client and servers share the host. Process RSS excludes the external database servers. No result is a production capacity estimate.

The client uses persistent HTTP connections. Each worker starts its next request when the last one finishes, without retry. Every request carries a distinct batch of OTLP JSON log records. The database grows across steps within each run. Rates and percentiles count only complete HTTP 200 responses. Readback time is separate. The verifier checks the cumulative total through the API. On SQLite it also checks batch identity and distinct bodies in each batch. The 256-writer tests also verify DuckDB and ClickHouse batch identities after shutdown. For the earlier runs, counts alone on the other two stores cannot rule out duplicates cancelling out losses. Every observed 503 supplied Retry-After.

## Go and Rust at 128 and 512 concurrent writers

The December 13 audit used Go at `f11723ebc` and the Rust release at `88be652a1`. Each server handled two waves of 512 requests, each carrying 512 distinct OTLP log records. The waves shared a fresh database. Default admission settings applied, with no client retries. The first wave attempted 262,144 rows and the second attempted another 262,144. The table shows accepted requests and throughput for each wave separately.

| Store | Runtime | Writers | 200 | 503 | Rows/s | p95 ms | Peak server MiB |
|---|---|---:|---:|---:|---:|---:|---:|
| SQLite | Go | 128 | 470 | 42 | 10,549 | 8,915.92 | 338.0 |
| SQLite | Rust | 128 | 512 | 0 | 16,971 | 5,357.86 | 375.3 |
| SQLite | Go | 512 | 134 | 378 | 9,827 | 6,442.90 | 516.2 |
| SQLite | Rust | 512 | 127 | 385 | 10,089 | 6,020.38 | 566.2 |
| DuckDB | Go | 128 | 512 | 0 | 103,593 | 891.94 | 454.6 |
| DuckDB | Rust | 128 | 512 | 0 | 264,871 | 263.90 | 312.5 |
| DuckDB | Go | 512 | 512 | 0 | 97,032 | 2,520.58 | 584.7 |
| DuckDB | Rust | 512 | 512 | 0 | 244,313 | 944.11 | 393.5 |
| PostgreSQL + ClickHouse | Go | 128 | 512 | 0 | 151,781 | 503.97 | 224.5 |
| PostgreSQL + ClickHouse | Rust | 128 | 512 | 0 | 223,347 | 319.25 | 130.0 |
| PostgreSQL + ClickHouse | Go | 512 | 512 | 0 | 136,489 | 1,745.07 | 327.5 |
| PostgreSQL + ClickHouse | Rust | 512 | 512 | 0 | 183,098 | 1,217.93 | 198.5 |

SQLite saturated. At 512 writers both servers rejected roughly three quarters of attempts. Rust returned 385 retryable 503s, seven more than Go in that wave. At 128 writers Rust accepted all requests while Go returned 42 retryable 503s. On DuckDB and PostgreSQL with ClickHouse neither implementation hit rejection in these two waves. Runtime and test processes shared the machine with other builds. One run cannot establish a capacity threshold or a consistent speed advantage.

Every 503 carried a retry hint. The batch audits found zero missing, unconfirmed or malformed batches on all six runs. Cumulative SQLite counts were 309,248 for Go and 327,168 for Rust. Each other run stored 524,288 rows. These tests cover log ingest. The native, metric, profile and trace suites use other workloads.

To repeat, set `SERVER` to one release executable and run the matching command from `backend-rust/`. The PostgreSQL test starts a disposable pair of servers.

```sh
python3 tests/load.py --clients 128 512 --batch 512 --requests 512 --audit
python3 tests/storage.py load --clients 128 512 --batch 512 --requests 512 --audit
```

## 256 simultaneous writers

Each run starts with a fresh database and attempts 512 requests of 1,024 distinct log records, with no retries. A broken pipe means the sender lost the connection before it could obtain a response. Both SQLite runs with the default 64 MiB prefetch budget failed the load test because of those transport errors. Every 503 had a Retry-After header. All six default runs passed the batch audit. Every acknowledged batch was present with the expected number of distinct bodies and no unconfirmed batch was found. The audit checks identity, counts and duplicates. It does not compare every attribute.

| Runtime and storage | Prefetch MiB | 200 | 503 | Broken pipes | Rows/s | p95 ms | Peak MiB | Rows stored |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| Go SQLite | 64 | 182 | 313 | 17 | 10670 | 12837.42 | 432.2 | 186368 |
| Go SQLite | 128 | 217 | 295 | 0 | 14267 | 10332.96 | 418.1 | 222208 |
| Rust SQLite | 64 | 253 | 238 | 21 | 16952 | 8461.92 | 419.4 | 259072 |
| Rust SQLite | 128 | 281 | 231 | 0 | 20782 | 7041.13 | 426.4 | 287744 |
| Go DuckDB | 64 | 512 | 0 | 0 | 171349 | 1673.25 | 650.7 | 524288 |
| Rust DuckDB | 64 | 512 | 0 | 0 | 128636 | 2235.22 | 499.1 | 524288 |
| Go PG + CH | 64 | 512 | 0 | 0 | 141355 | 2280.47 | 484.7 | 524288 |
| Rust PG + CH | 64 | 512 | 0 | 0 | 82850 | 3971.3 | 241.2 | 524288 |

The follow-up with 128 MiB removed the broken pipes in this run. Both implementations can reject a request before reading its body when prefetch space is exhausted. More space allows more uploads to finish before they wait for admission. These observations are consistent with that explanation. They do not prove the cause or establish a safe production setting. The default stays unchanged. The SQLite verifier now allows 60 seconds for the separate readback. The writers retain their 20-second deadline.

Use the same SERVER selection as the other runs. DuckDB auditing needs its command line client. All tests use disposable stores.

```sh
python3 tests/load.py --clients 256 --batch 1024 --requests 512 --audit
python3 tests/load.py --clients 256 --batch 1024 --requests 512 --audit --prefetch-mb 128
python3 tests/storage.py load --clients 256 --batch 1024 --requests 512 --audit
```

### Rust response handling after the first burst

Telling clients to close the connection on early rejection still left 18 broken pipes on the next default-budget run. Rust now consumes a rejected body one frame at a time for up to 250 ms when its length is known and at most 512 KiB. This work runs outside the ingest slots. A larger or unknown body, an error or an elapsed deadline still closes the connection. This is a deliberate change from the original failure behavior. It gives the sender time to read the retry instruction. The storage and prefetch limits are unchanged.

All three fresh SQLite reruns used the default 64 MiB budget and the same 256 writers, 512 attempts and 1,024 rows per request. No client reported a broken pipe or timeout. Every 503 carried Retry-After. Every acknowledged batch was present once. Overload remains significant. The server accepted 41–51% of the requests in these short runs.

| Run | HTTP 200 | HTTP 503 | Rows/s | p95 ms | Peak MiB | Rows confirmed and stored |
|---|---:|---:|---:|---:|---:|---:|
| 1 | 210 | 302 | 13,636 | 8,666 | 394.2 | 215,040 |
| 2 | 259 | 253 | 18,349 | 7,268 | 430.4 | 265,216 |
| 3 | 250 | 262 | 17,550 | 7,523 | 438.4 | 256,000 |

With prefetch disabled and just two admission slots, 128 clients sent another 256 batches of 1,024 rows. Nine requests succeeded and 247 received a retryable 503. All 9,216 acknowledged rows were verified. The same test can be run with `python3 tests/load.py --clients 128 --requests 256 --batch 1024 --prefetch-mb 0 --slots 2`.

## Mixed traffic

The mixed test exercises native symbolication and both query languages while the asynchronous monitor and delivery workers are running. Eight clients send 2,048 JavaScript exceptions across 256 compressed reports. Sixteen send 65,536 OTLP logs. Four run 64 PromQL and 64 LogQL requests. The test also queues a failure followed by a recovery and verifies both webhook signatures and severities. Each run checked the exact symbolicated stack and count, total log count, a filtered time window, PromQL output and final monitor state. All six passed. Notification latency includes the time from the run request through receipt by the local HTTP server.

The Go reference here comes from the supplemental LogQL branch at `0a266b230`. Other server benchmarks use `f11723ebc`. These are short local runs. Other tests ran concurrently and queries read small windows. The Rust DuckDB run in particular showed higher query latency than Go. The Rust server shares a single telemetry connection among writers and readers.

| Runtime and storage | Elapsed s | Native p95 ms | Logs p95 ms | PromQL p95 ms | LogQL p95 ms | Down ms | Recovery ms |
|---|---:|---:|---:|---:|---:|---:|---:|
| Go SQLite | 5.93 | 473.0 | 461.9 | 667.2 | 573.1 | 14 | 66 |
| Rust SQLite | 3.18 | 180.2 | 183.6 | 171.7 | 168.8 | 289 | 135 |
| Go DuckDB | 1.18 | 65.3 | 67.9 | 12.3 | 10.5 | 17 | 38 |
| Rust DuckDB | 3.53 | 139.7 | 147.0 | 141.0 | 140.9 | 287 | 256 |
| Go PG + CH | 1.59 | 71.1 | 95.9 | 55.1 | 102.1 | 58 | 42 |
| Rust PG + CH | 2.95 | 111.2 | 113.0 | 113.5 | 108.8 | 285 | 78 |

```sh
python3 tests/mixed.py
python3 tests/storage.py case mixed.Mixed
```

## Larger batches

Each step attempts 512 requests of 1,024 rows, for 1,572,864 attempts across the three steps. Go SQLite hit the 20 s client deadline. At the final read there were 31 more stored batches than confirmed successes, across 32 timeouts. A timeout is an uncertain write. Automatically replaying those batches could duplicate data. The harness failed this run as intended. Rust SQLite shed requests at 128 clients and accounted for every acknowledged batch. Its first read at 524,288 rows took 9.6 seconds.

| Runtime and storage | Clients | 200 | 503 | Timeout | Rows/s | p95 ms | p99 ms | Peak MiB | Confirmed rows | Read rows | Read ms |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| Go SQLite | 32 | 508 | 4 | 0 | 11956 | 6842.4 | 9281.07 | 572.1 | 520192 | 520192 | 1561.9 |
| Go SQLite | 64 | 426 | 73 | 13 | 6278 | 15236.35 | 18369.32 | 782.1 | 956416 | 968704 | 2493.8 |
| Go SQLite | 128 | 208 | 285 | 19 | 3736 | 17234.12 | 19240.65 | 992.7 | 1169408 | 1201152 | 2404.8 |
| Rust SQLite | 32 | 512 | 0 | 0 | 18009 | 2402.6 | 2414.19 | 717.8 | 524288 | 524288 | 9609.6 |
| Rust SQLite | 64 | 512 | 0 | 0 | 14165 | 5051.77 | 5095.27 | 1010.6 | 1048576 | 1048576 | 6342.8 |
| Rust SQLite | 128 | 356 | 156 | 0 | 12343 | 8027.3 | 9140.58 | 1074.7 | 1413120 | 1413120 | 339.1 |
| Go DuckDB | 32 | 512 | 0 | 0 | 199052 | 303.4 | 437.5 | 544.2 | 524288 | 524288 | 88.5 |
| Go DuckDB | 64 | 512 | 0 | 0 | 168528 | 435.93 | 503.02 | 1054.0 | 1048576 | 1048576 | 163.8 |
| Go DuckDB | 128 | 512 | 0 | 0 | 196672 | 788.31 | 848.1 | 1090.5 | 1572864 | 1572864 | 258.6 |
| Rust DuckDB | 32 | 512 | 0 | 0 | 140305 | 531.1 | 533.24 | 369.2 | 524288 | 524288 | 9.9 |
| Rust DuckDB | 64 | 512 | 0 | 0 | 113255 | 740.76 | 743.51 | 516.8 | 1048576 | 1048576 | 13.6 |
| Rust DuckDB | 128 | 512 | 0 | 0 | 102530 | 1823.84 | 2389.35 | 552.6 | 1572864 | 1572864 | 19.3 |
| Go PG + CH | 32 | 512 | 0 | 0 | 227213 | 303.81 | 381.03 | 271.7 | 524288 | 524288 | 19.0 |
| Go PG + CH | 64 | 512 | 0 | 0 | 226906 | 442.58 | 523.91 | 338.4 | 1048576 | 1048576 | 18.5 |
| Go PG + CH | 128 | 512 | 0 | 0 | 231362 | 686.55 | 807.15 | 379.7 | 1572864 | 1572864 | 23.3 |
| Rust PG + CH | 32 | 512 | 0 | 0 | 124386 | 292.6 | 306.57 | 127.1 | 524288 | 524288 | 10.7 |
| Rust PG + CH | 64 | 512 | 0 | 0 | 125771 | 549.78 | 556.52 | 156.0 | 1048576 | 1048576 | 12.8 |
| Rust PG + CH | 128 | 512 | 0 | 0 | 118575 | 1165.31 | 1178.85 | 216.7 | 1572864 | 1572864 | 16.8 |

## Smaller batches

256 requests of 512 rows per step. The three early Go SQLite rejections did not recur at 64 clients. Treat the first failure as an observation under variable contention.

| Runtime and storage | Clients | 200 | 503 | Timeout | Rows/s | p95 ms | p99 ms | Peak MiB | Confirmed rows | Read rows | Read ms |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| Go SQLite | 1 | 256 | 0 | 0 | 11964 | 64.08 | 203.1 | 299.2 | 131072 | 131072 | 107.8 |
| Go SQLite | 4 | 256 | 0 | 0 | 9685 | 669.46 | 2203.09 | 331.1 | 262144 | 262144 | 74.0 |
| Go SQLite | 16 | 254 | 2 | 0 | 10448 | 1898.75 | 3134.12 | 400.0 | 392192 | 392192 | 161.0 |
| Go SQLite | 32 | 255 | 1 | 0 | 11431 | 3607.64 | 5039.54 | 477.3 | 522752 | 522752 | 334.7 |
| Go SQLite | 64 | 256 | 0 | 0 | 7919 | 6898.42 | 8918.12 | 560.2 | 653824 | 653824 | 1484.3 |
| Rust SQLite | 1 | 256 | 0 | 0 | 26268 | 52.5 | 166.03 | 164.1 | 131072 | 131072 | 8.9 |
| Rust SQLite | 4 | 256 | 0 | 0 | 20385 | 213.59 | 251.46 | 336.0 | 262144 | 262144 | 15.8 |
| Rust SQLite | 16 | 256 | 0 | 0 | 18127 | 576.68 | 621.82 | 511.3 | 393216 | 393216 | 22.3 |
| Rust SQLite | 32 | 256 | 0 | 0 | 17413 | 1073.87 | 1150.88 | 698.6 | 524288 | 524288 | 28.6 |
| Rust SQLite | 64 | 256 | 0 | 0 | 16688 | 2101.89 | 2273.7 | 871.7 | 655360 | 655360 | 1972.5 |
| Go DuckDB | 1 | 256 | 0 | 0 | 40748 | 13.47 | 18.13 | 253.9 | 131072 | 131072 | 26.0 |
| Go DuckDB | 4 | 256 | 0 | 0 | 127351 | 16.4 | 91.35 | 313.6 | 262144 | 262144 | 42.8 |
| Go DuckDB | 16 | 256 | 0 | 0 | 173620 | 110.71 | 130.92 | 448.6 | 393216 | 393216 | 63.9 |
| Go DuckDB | 32 | 256 | 0 | 0 | 153141 | 207.2 | 302.67 | 599.0 | 524288 | 524288 | 86.5 |
| Go DuckDB | 64 | 256 | 0 | 0 | 144501 | 352.17 | 392.74 | 706.9 | 655360 | 655360 | 129.7 |
| Rust DuckDB | 1 | 256 | 0 | 0 | 112973 | 4.79 | 8.2 | 114.9 | 131072 | 131072 | 6.5 |
| Rust DuckDB | 4 | 256 | 0 | 0 | 129924 | 14.87 | 66.71 | 137.5 | 262144 | 262144 | 7.0 |
| Rust DuckDB | 16 | 256 | 0 | 0 | 105005 | 282.77 | 284.51 | 230.8 | 393216 | 393216 | 9.3 |
| Rust DuckDB | 32 | 256 | 0 | 0 | 87605 | 497.41 | 501.02 | 319.0 | 524288 | 524288 | 9.6 |
| Rust DuckDB | 64 | 256 | 0 | 0 | 87557 | 672.67 | 680.04 | 357.5 | 655360 | 655360 | 9.1 |
| Go PG + CH | 1 | 256 | 0 | 0 | 7267 | 71.3 | 72.19 | 83.6 | 131072 | 131072 | 17.1 |
| Go PG + CH | 4 | 256 | 0 | 0 | 10950 | 191.82 | 192.15 | 94.1 | 262144 | 262144 | 12.5 |
| Go PG + CH | 16 | 256 | 0 | 0 | 41155 | 204.81 | 206.4 | 143.9 | 393216 | 393216 | 11.9 |
| Go PG + CH | 32 | 256 | 0 | 0 | 75985 | 236.2 | 239.56 | 190.5 | 524288 | 524288 | 12.5 |
| Go PG + CH | 64 | 256 | 0 | 0 | 75099 | 451.12 | 454.38 | 190.5 | 655360 | 655360 | 13.1 |
| Rust PG + CH | 1 | 256 | 0 | 0 | 85599 | 7.27 | 10.01 | 19.1 | 131072 | 131072 | 20.8 |
| Rust PG + CH | 4 | 256 | 0 | 0 | 98234 | 26.02 | 28.73 | 27.4 | 262144 | 262144 | 10.8 |
| Rust PG + CH | 16 | 256 | 0 | 0 | 89147 | 142.1 | 160.42 | 52.1 | 393216 | 393216 | 13.3 |
| Rust PG + CH | 32 | 256 | 0 | 0 | 91120 | 183.81 | 185.33 | 77.2 | 524288 | 524288 | 12.1 |
| Rust PG + CH | 64 | 256 | 0 | 0 | 84597 | 443.76 | 446.17 | 92.2 | 655360 | 655360 | 12.7 |

## Two ingest slots with no wait

64 requests of 512 rows per step. Both SQLite servers first signalled overload at four clients.

| Runtime and storage | Clients | 200 | 503 | Timeout | Rows/s | p95 ms | p99 ms | Peak MiB | Confirmed rows | Read rows | Read ms |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| Go SQLite | 1 | 64 | 0 | 0 | 19984 | 33.11 | 76.68 | 130.8 | 32768 | 32768 | 5.0 |
| Go SQLite | 4 | 32 | 32 | 0 | 11580 | 125.64 | 155.5 | 165.4 | 49152 | 49152 | 19.7 |
| Go SQLite | 16 | 8 | 56 | 0 | 11847 | 170.68 | 170.68 | 171.3 | 53248 | 53248 | 12.9 |
| Go SQLite | 32 | 4 | 60 | 0 | 11587 | 93.5 | 93.5 | 171.3 | 55296 | 55296 | 9.3 |
| Rust SQLite | 1 | 64 | 0 | 0 | 55624 | 14.75 | 45.48 | 41.4 | 32768 | 32768 | 1.9 |
| Rust SQLite | 4 | 32 | 32 | 0 | 30550 | 120.67 | 121.68 | 59.1 | 49152 | 49152 | 3.0 |
| Rust SQLite | 16 | 8 | 56 | 0 | 19567 | 127.2 | 127.2 | 86.9 | 53248 | 53248 | 3.7 |
| Rust SQLite | 32 | 4 | 60 | 0 | 33875 | 35.32 | 35.32 | 91.8 | 55296 | 55296 | 2.6 |
| Rust DuckDB | 1 | 64 | 0 | 0 | 111448 | 5.21 | 10.86 | 90.8 | 32768 | 32768 | 3.9 |
| Rust DuckDB | 4 | 14 | 50 | 0 | 125329 | 10.74 | 10.74 | 100.4 | 39936 | 39936 | 3.6 |
| Rust DuckDB | 16 | 7 | 57 | 0 | 111396 | 13.65 | 13.65 | 104.5 | 43520 | 43520 | 3.4 |
| Rust DuckDB | 32 | 6 | 58 | 0 | 105085 | 20.12 | 20.12 | 108.5 | 46592 | 46592 | 3.7 |

## Uploads of every kind

The runs above send logs. `tests/upload_times.py` sends every other kind of upload to an idle server, five times each, and prints the median time. It exists because traces, issues, AI calls and profile samples were once stored with one statement a row, which took DuckDB 400 ms for 300 spans and held up every other write. These are times on DuckDB, in milliseconds.

| Upload | Go | Rust |
|---|---:|---:|
| 500 logs | 7 | 5 |
| 500 inner spans | 13 | 9 |
| 500 endpoints | 17 | 15 |
| 500 tasks | 11 | 11 |
| 500 AI calls | 24 | 18 |
| 500 span errors | 27 | 16 |
| 300 log errors | 13 | 8 |
| 100 sessions | 201 | 210 |
| 300 histograms | 4 | 6 |
| native report | 18 | 12 |
| 1500 samples | 2,160 | 2,430 |

```sh
TEST_TELEMETRY=duckdb SERVER=/path/to/server python3 tests/upload_times.py
```

## Memory

On glibc the server hands freed memory back every ten seconds (`malloc_trim`). Without that, glibc kept what the threads of finished requests had freed: two writers and three readers for 40 seconds left the SQLite build at 1,165 MB of its own memory, of which about 200 MB was in use. With it the same load peaks at 500 to 750 MB, as Go does, and falls to about 100 MB afterwards. Musl builds use mimalloc and have no need of it.

## Reproduction

Run from backend-rust/ with SERVER pointing to the appropriate standalone binary and TMPDIR pointing to a scratch volume with several GiB free. Each invocation starts an isolated instance. PostgreSQL and ClickHouse need initdb, pg_ctl and clickhouse on PATH. The Go executable is built from f11723ebc. DuckDB and ClickHouse use their own build variants.

```sh
python3 tests/load.py
python3 tests/load.py --clients 32 64 128 --batch 1024 --requests 512
python3 tests/load.py --slots 2 --requests 64 --clients 1 4 16 32
python3 tests/storage.py load
python3 tests/storage.py load --clients 32 64 128 --batch 1024 --requests 512
```

The embedded runs use persistent storage under TMPDIR. In the disposable external cluster PostgreSQL fsync is disabled. Go uses native ClickHouse TCP, Rust uses HTTP. The initial Go small-batch ClickHouse run used the installed async insert default. Later external runs explicitly disabled server-side async inserts. The large-batch generator covers logs only. The separate mixed test exercises concurrent traffic for a few seconds. Neither test characterizes sustained retention, long queries or unattended monitor scheduling.

## One million rows per configuration

The next run doubled the burst to 1,024 requests with 1,024 rows each. Each configuration started empty, used 256 concurrent clients with the default limits and received 1,048,576 attempted log rows. The Go reference was f11723ebc and the Rust revision was 124347bbf. These were sequential, single runs on the same development host.

| Runtime and storage | 200 | 503 | Transport failures | Rows/s acknowledged | p95 ms | Peak server MiB | Rows stored |
|---|---:|---:|---:|---:|---:|---:|---:|
| Go SQLite | 379 | 594 | 51 | 13,015 | 11,065 | 505 | 389,120 |
| Rust SQLite | 482 | 542 | 0 | 18,781 | 7,094 | 789 | 493,568 |
| Go DuckDB | 1,024 | 0 | 0 | 204,123 | 1,413 | 851 | 1,048,576 |
| Rust DuckDB | 1,024 | 0 | 0 | 126,671 | 2,278 | 680 | 1,048,576 |
| Go PostgreSQL + ClickHouse | 1,024 | 0 | 0 | 240,582 | 1,204 | 447 | 1,048,576 |
| Rust PostgreSQL + ClickHouse | 1,024 | 0 | 0 | 135,591 | 1,957 | 323 | 1,048,576 |

Go SQLite failed the audit. It had 50 broken pipes and one timeout, and the database held 1,024 more rows than the 388,096 confirmed to the client. A retry after an ambiguous response could duplicate a batch. All five other runs passed identity and count checks. Both SQLite servers rejected over half of the attempted writes with retry hints. Rust SQLite used more memory than Go in this run. Rust sustained about 62% of Go throughput on DuckDB and 56% on ClickHouse. The load did not establish saturation on those two stores.

Set SERVER to the appropriate executable before running each command. Use the first command for SQLite or DuckDB, and the second for the external pair.

```sh
python3 tests/load.py --clients 256 --batch 1024 --requests 1024 --audit
python3 tests/storage.py load --clients 256 --batch 1024 --requests 1024 --audit
```

## Repeat after the shutdown changes

Rust commit `640b78a8e` repeated the 256-client run with 1,024 requests of 1,024 rows each. Each response was checked against the stored batch identifiers. The mixed test ran separately on fresh databases.

| Rust configuration | HTTP 200 | HTTP 503 | Stored rows | Confirmed rows/s | p95 ms | Peak RSS MiB | Final read ms |
|---|---:|---:|---:|---:|---:|---:|---:|
| SQLite | 480 | 544 | 491,520 | 18,498 | 7,155.52 | 703.9 | 10,377.2 |
| DuckDB | 1,024 | 0 | 1,048,576 | 125,595 | 2,308.39 | 606.3 | 15.8 |
| PostgreSQL + ClickHouse | 1,024 | 0 | 1,048,576 | 135,497 | 1,956.00 | 330.9 | 12.2 |

All confirmed rows survived. No unconfirmed batches appeared. All 544 overload responses included a retry hint. The final SQLite read took over ten seconds. These results apply to the stated workload and build. The larger stores still had no rejected batches at this concurrency.

| Mixed test | Seconds | Native p95 ms | Logs p95 ms | PromQL p95 ms | LogQL p95 ms | Down / recovery ms |
|---|---:|---:|---:|---:|---:|---:|
| SQLite | 2.28 | 126.7 | 127.6 | 127.2 | 126.9 | 304 / 70 |
| DuckDB | 3.07 | 101.7 | 100.0 | 99.7 | 100.0 | 269 / 236 |
| PostgreSQL + ClickHouse | 2.70 | 110.3 | 109.7 | 110.2 | 110.7 | 276 / 223 |

## 384 writers and 2,048 rows per request

Each run submitted 768 requests in two waves for 1,572,864 attempted rows. With Rust server code at `1d0963442`, PostgreSQL with ClickHouse confirmed all 768. DuckDB confirmed 755, returned 12 HTTP 503s and had one broken pipe. SQLite confirmed 174, returned 213 HTTP 503s and had 381 broken pipes. No confirmed or unconfirmed batch IDs differed from storage. A broken pipe still matters because the client cannot tell whether it should retry.

These bodies exceeded the original 512 KiB drain threshold for refused requests. Commit `9b287de70` increased the bound to 2 MiB and the drain deadline to one second. A rejected request drains in frames without taking an ingest slot. A larger or unknown-length rejected body may still see a closed connection. The test in `overload_tests` checks both sides of the new cutoff.

### Repeat with the larger drain bound

Server build `0dad592e6`, default admission and prefetch settings, no retry. Additional CLI checks shared the host for part of the run. Rates count confirmed rows only. Peak RSS covers the Rust server process, excluding the client and external databases.

| Rust configuration | HTTP 200 | HTTP 503 | Stored rows | Confirmed rows/s | p95 ms | Peak RSS MiB | Final read ms |
|---|---:|---:|---:|---:|---:|---:|---:|
| SQLite | 173 | 595 | 354,304 | 17,851 | 10,696.64 | 679.6 | 24.3 |
| DuckDB | 729 | 39 | 1,492,992 | 144,990 | 5,473.23 | 741.3 | 18.2 |
| PostgreSQL + ClickHouse | 768 | 0 | 1,572,864 | 163,388 | 4,734.27 | 359.4 | 12.8 |

All 634 refusals returned a retry hint. There were no broken pipes, timeouts, missing confirmed rows, duplicate bodies or unconfirmed batches in the repeat. SQLite refused 77.5% and DuckDB refused 5.1% of the requests. ClickHouse approached five seconds at p95. This run gives a lower bound for its saturation point, without establishing how much more load it would take to start rejecting work.

| Separate mixed test | Seconds | Native p95 ms | Logs p95 ms | PromQL p95 ms | LogQL p95 ms | Down / recovery ms |
|---|---:|---:|---:|---:|---:|---:|
| SQLite | 2.29 | 143.5 | 140.5 | 124.6 | 125.5 | 307 / 117 |
| DuckDB | 3.19 | 148.4 | 146.7 | 135.7 | 140.7 | 287 / 88 |
| PostgreSQL + ClickHouse | 2.73 | 96.4 | 94.5 | 93.7 | 94.1 | 286 / 228 |

Use a fresh disposable instance for each command. Set SERVER to the appropriate executable. The last two commands start their own database processes.

```sh
python3 tests/load.py --clients 384 --batch 2048 --requests 768 --audit
python3 tests/mixed.py
python3 tests/storage.py load --clients 384 --batch 2048 --requests 768 --audit
python3 tests/storage.py case mixed.Mixed
```

## 512 writers and the log write bottleneck

Each process received 1,024 requests of 2,048 rows in two waves per client, 2,097,152 attempts per configuration. Each run used a fresh database and the default admission limits. Results include all responses and transport failures. Latencies and throughput count successful requests. The Go baseline is f11723ebc. The initial Rust run is 48891995c. The repeat is c0e0f72d4.

| Build and storage | 200 | 503 | Broken pipes | Rows stored | Confirmed rows/s | p95 ms | Peak RSS MiB | Final read ms |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| Go SQLite | 151 | 210 | 663 | 309,248 | 13,552 | 15,344.47 | 622.0 | 350.9 |
| Initial Rust SQLite | 177 | 847 | 0 | 362,496 | 18,244 | 10,663.55 | 719.8 | 29.3 |
| Repeat Rust SQLite | 189 | 835 | 0 | 387,072 | 20,538 | 9,483.58 | 757.8 | 25.1 |
| Go DuckDB | 1,024 | 0 | 0 | 2,097,152 | 243,802 | 4,303.45 | 1,239.0 | 350.0 |
| Initial Rust DuckDB | 788 | 236 | 0 | 1,613,824 | 146,806 | 5,478.78 | 782.2 | 18.6 |
| Repeat Rust DuckDB | 1,024 | 0 | 0 | 2,097,152 | 433,347 | 2,341.15 | 617.6 | 18.5 |
| Go PostgreSQL + ClickHouse | 1,024 | 0 | 0 | 2,097,152 | 231,545 | 4,604.94 | 620.3 | 37.1 |
| Initial Rust PostgreSQL + ClickHouse | 749 | 275 | 0 | 1,533,952 | 123,991 | 5,489.39 | 388.5 | 14.9 |
| Repeat Rust PostgreSQL + ClickHouse | 1,024 | 0 | 0 | 2,097,152 | 346,687 | 2,959.12 | 434.4 | 14.3 |

Originally, converting attributes and appending each batch held the only telemetry connection until commit. On DuckDB and ClickHouse, ordinary log batches now use up to four independent connections. Each ClickHouse writer owns a separate buffer while sharing the HTTP client. Event-bearing batches stay on the original connection because they can also change sessions and issues. SQLite still has one writer. The differences between the two SQLite runs illustrate variation between runs.

The repeat cut DuckDB p95 by 57% and ClickHouse p95 by 46%. SQLite refused 81.5% of requests and remains overloaded on this workload. A server delivering a retry hint still needs clients that back off and enough spare capacity to drain their queues. These runs deliberately disabled retries.

## 768 writers

The follow-up on the two stores that accepted the full 512-writer repeat used 1,536 requests of 2,048 rows per configuration, 3,145,728 row attempts. Both reached overload somewhere between these two tested levels on this host. There is no single measured cutoff within that interval.

| Runtime and storage | 200 | 503 | Broken pipes | Rows stored | Confirmed rows/s | p95 ms | Peak RSS MiB | Final read ms |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| Go DuckDB | 1,101 | 200 | 235 | 2,254,848 | 211,521 | 5,161.46 | 1,381.4 | 357.2 |
| Rust DuckDB | 1,124 | 412 | 0 | 2,301,952 | 416,720 | 2,644.26 | 650.7 | 18.8 |
| Go PostgreSQL + ClickHouse | 1,107 | 217 | 212 | 2,267,136 | 227,177 | 4,910.92 | 711.3 | 21.5 |
| Rust PostgreSQL + ClickHouse | 1,123 | 413 | 0 | 2,299,904 | 336,556 | 3,223.20 | 428.1 | 15.8 |

All 512- and 768-writer runs matched the distinct batch audit, including the three Go runs that failed the transport check. Every 503 had Retry-After. Every Rust request in those runs ended with an HTTP response. Go clients encountered broken pipes during overload on three runs. No failed request appeared in the readback on those runs.

The separate mixed workload exercised 2,048 symbolicated errors, 65,536 new OTLP log rows, 128 queries, a monitor outage and recovery, and both signed webhook notices on the repeat build.

| Storage | Seconds | Native p95 ms | Logs p95 ms | PromQL p95 ms | LogQL p95 ms | Down / recovery ms |
|---|---:|---:|---:|---:|---:|---:|
| SQLite | 2.26 | 118.4 | 117.7 | 116.5 | 116.5 | 301 / 58 |
| DuckDB | 2.33 | 125.6 | 55.5 | 125.0 | 124.7 | 290 / 157 |
| PostgreSQL + ClickHouse | 1.82 | 94.0 | 32.4 | 86.7 | 89.7 | 291 / 97 |

Set SERVER to the matching binary and run the applicable lines separately. The DuckDB audit requires the duckdb executable. The pgch harness starts disposable PostgreSQL and ClickHouse servers. For normal regression checks the scripts use 16 writers, 64 requests of 256 rows each and --require-all to fail on a single refusal.

```sh
python3 tests/load.py --clients 512 --batch 2048 --requests 1024 --audit
python3 tests/load.py --clients 768 --batch 2048 --requests 1536 --audit
python3 tests/storage.py load --clients 512 --batch 2048 --requests 1024 --audit
python3 tests/storage.py load --clients 768 --batch 2048 --requests 1536 --audit
```

## 1,024 writers with one retry

Each of 1,024 clients submitted one batch of 2,048 distinct rows for 2,097,152 intended rows per configuration. `tests/retry.py` waits for the longest Retry-After among the 503 responses, two seconds in every run, then resubmits those exact batches once with eight clients. It leaves a transport failure unconfirmed. Blindly replaying a request with an unknown outcome could duplicate an accepted batch.

| Server and storage | Initial 200 | Initial 503 | Broken pipes | Retry 200 | Retry 503 | Verified rows | Total seconds |
|---|---:|---:|---:|---:|---:|---:|---:|
| Go SQLite | 87 | 246 | 691 | 237 | 9 | 663,552 | 74.92 |
| Rust SQLite | 117 | 907 | 0 | 907 | 0 | 2,097,152 | 216.46 |
| Go DuckDB | 540 | 170 | 314 | 170 | 0 | 1,454,080 | 11.30 |
| Rust DuckDB | 596 | 428 | 0 | 428 | 0 | 2,097,152 | 9.64 |
| Go PostgreSQL + ClickHouse | 606 | 173 | 245 | 173 | 0 | 1,595,392 | 10.01 |
| Rust PostgreSQL + ClickHouse | 593 | 431 | 0 | 431 | 0 | 2,097,152 | 8.85 |

All six storage audits matched the acknowledged batch IDs and row counts. Every Rust request received a response, and all 6,291,456 intended Rust rows across the three runs were accounted for after one retry. The Go runs failed the requirement that every request ultimately succeed. In these runs no unconfirmed request appeared in storage. There is no general guarantee of idempotence.

SQLite is still the first bottleneck. Rust SQLite initially refused 88.6% of the requests, and draining its backlog took 202.66 seconds. Draining the DuckDB and ClickHouse backlogs took 2.74 and 2.61 seconds. The retry was performed by the test client. The server does not retain refused batches.

These are recovery checks with other tests sharing the machine and the workload at a lower scheduling priority (nice 8). The durations include starting client threads, waiting and retrying, and exclude verification. They cannot establish production capacity or compare speed at equal completed work. The server revisions were f11723ebc and 411a88c14a9c.

```sh
# Set SERVER to the matching executable for each run.
python3 tests/retry.py --batch 2048 --clients 1024 --requests 1024 --retry-clients 8
python3 tests/retry.py --pgch --batch 2048 --clients 1024 --requests 1024 --retry-clients 8
```

A smaller version with `--batch 128 --clients 32 --requests 64 --retry-clients 1 --slots 2` forces admission pressure without requiring a thousand threads. It verified 8,192 rows on each Rust build.
