# Concurrent ingest and overload

These are single runs on a shared Linux host with eight logical CPUs and 16 GiB RAM. Other builds and services were active. The client and servers share the host. Process RSS excludes the external database servers. No result is a production capacity estimate.

The client uses persistent HTTP connections. Each worker starts its next request when the last one finishes, without retry. Every request carries a distinct batch of OTLP JSON log records. The database grows across steps within each run. Rates and percentiles count only complete HTTP 200 responses. Readback time is separate. The verifier checks the cumulative total through the API. On SQLite it also checks batch identity and distinct bodies in each batch. The 256-writer tests also verify DuckDB and ClickHouse batch identities after shutdown. For the earlier runs, counts alone on the other two stores cannot rule out duplicates cancelling out losses. Every observed 503 supplied Retry-After.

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

## Reproduction

Run from rust/ with SERVER pointing to the appropriate standalone binary and TMPDIR pointing to a scratch volume with several GiB free. Each invocation starts an isolated instance. PostgreSQL and ClickHouse need initdb, pg_ctl and clickhouse on PATH. The Go executable is built from f11723ebc. DuckDB and ClickHouse use their own build variants.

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
