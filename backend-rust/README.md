# Traceway in Rust

This worktree contains an experimental Rust implementation of the standalone server, Playwright runner and both CLI editions. The Go backend and CLI at `f11723ebc` remain the behavioral references. All Rust code lives under `backend-rust/`. The server uses Axum with a choice of three storage configurations. The CLIs use Clap and reqwest. The binaries run independently of Go.

Start with [the behavior and edge-case catalog](BEHAVIOR.md) and [the measurements](BENCHMARKS.md), including [mixed traffic, large-batch ingest and overload](LOAD.md). Run `./check.sh --require-coverage --missing` to detect regressions in the route and command inventories.

## Audit and source size

[The endpoint checklist](ENDPOINTS.md) covers the API, preflights, OAuth discovery, MCP, static routes and fallback. [The middleware audit](MIDDLEWARE.md) describes the checks and open questions. [Load measurements](LOAD.md) include 503 counts and database readback. A route check covers the listed cases. See [remaining gaps](#what-the-tests-cover) before replacing any deployment.

Run `./audit.sh` with the Go and Rust toolchains and test dependencies installed. This builds disposable SQLite servers with query tracing, runs the shared suites, compares ingestion and query results, and regenerates the endpoint checklist. It needs the local Git object `c0f5c3392` for Go Loki. The probes only record route templates, statuses and schema table names. Release builds exclude the probes. Set `SYNTHETICS_PLAYWRIGHT_DIR` as described below to include the optional browser cases.

Run `python3 tests/loc.py` to count physical source lines, including comments and blanks. Both backend counts include the runner. Rust includes the build script. Neither includes the CLI, generated build outputs, SQL migrations, bundled assets or Python tests. Rust test lines count trailing test modules. The black-box suite is in [tests](tests/).

| Backend source | Implementation | Language-native tests | Standalone tools | Total |
|---|---:|---:|---:|---:|
| Go rewrite base `f11723ebc` | 106,821 | 59,062 | 806 | 166,689 |
| Go checkout `c0f5c3392` | 112,730 | 60,911 | 806 | 174,447 |
| Rust | 29,786 | 191 | 0 | 29,977 |

## Build and run locally

Run these commands from `backend-rust/` on Linux. The build needs a Rust 2024 toolchain and a C compiler for bundled SQLite, pkg-config, and OpenSSL headers for TCP monitors. The probe tests use the openssl command. Cargo embeds SQL migrations and the prebuilt dashboard in the sibling backend directory. Leave those files in place.

```sh
cargo build --release --workspace --locked
./target/release/traceway --help
./target/release/traceway-write --help

data=$(mktemp -d)
export JWT_SECRET=$(openssl rand -hex 32)
export PORTS=8082 SQLITE_PATH="$data/traceway.db"
./target/release/traceway-rust
```

The server listens on all IPv4 interfaces on the configured PORTS. The default is 80 and 8082. Use an isolated host for testing. A busy port produces a warning if another listener succeeds. The embedded builds create separate application and telemetry databases. Keep the same signing key across restarts. Use disposable files. Starting the server applies migrations. Never open a live deployment's database or run two processes on the same pair of files.

Open the dashboard at http://127.0.0.1:8082/. For a manual trial, run the following in a second Bash terminal in `backend-rust/`. This creates an isolated account and CLI profile. Registration requires an empty database. The login URL is explicit because the CLI defaults to the hosted service.

```sh
base=http://127.0.0.1:8082
profile=$(mktemp -d)
export XDG_STATE_HOME="$profile/state" XDG_CONFIG_HOME="$profile/config"
password=$(openssl rand -hex 20)
curl -fsS -o /dev/null -H 'Content-Type: application/json' --data-binary @- "$base/api/register" <<JSON
{"email":"owner@example.com","password":"$password","name":"Owner","organizationName":"Labs","timezone":"UTC","projectName":"Orders","framework":"opentelemetry"}
JSON
cli=./target/release/traceway
printf '%s\n' "$password" | "$cli" login --url "$base" --username owner@example.com --password-stdin
"$cli" projects list --output json
project=$("$cli" projects list --output json | python3 -c 'import json,sys; print(json.load(sys.stdin)[0]["id"])')
"$cli" projects use "$project"
"$cli" exceptions list --since 1h --output json
"$cli" logout
```

## Other storage builds

Cargo writes each server build to the same output path. Copy the executable before switching features. The two optional features are mutually exclusive. Build the matching Go reference with the tags shown below.

```sh
lab=$(mktemp -d)
(cd ../backend && go build -tags telemetry_duckdb -o "$lab/go-duckdb" ./cmd/traceway)
DUCKDB_LIB_DIR=/usr/lib cargo build --release --locked -p traceway-rust --features duckdb
cp target/release/traceway-rust "$lab/rust-duckdb"
SERVER="$lab/rust-duckdb" PEER="$lab/go-duckdb" tests/duckdb.sh

(cd ../backend && go build -tags 'transactional_pg telemetry_ch' -o "$lab/go-pgch" ./cmd/traceway)
cargo build --release --locked -p traceway-rust --features pgch
cp target/release/traceway-rust "$lab/rust-pgch"
SERVER="$lab/rust-pgch" PEER="$lab/go-pgch" tests/pgch.sh
```

The DuckDB build needs a local DuckDB shared library. Adjust DUCKDB_LIB_DIR for its installation. Tests here used DuckDB 2.0.1 with the file format pinned to v1.5.0 for the Go reader. The configuration database stays in SQLite.

The external build needs libpq and Clang at build time. The test scripts need initdb, pg_ctl and clickhouse on PATH. The scripts start throwaway servers bound to loopback. For a manual trial set DB_TYPE=postgres and configure the database variables listed in [the environment reference](../dev-docs/environment.md), The Rust client uses ClickHouse HTTP, the Go client the native TCP address. Without CLICKHOUSE_HTTP_URL, Rust derives the HTTP address from Go's CLICKHOUSE_SERVER host and CLICKHOUSE_TLS (http://host:8123, or https://host:8443 unless CLICKHOUSE_TLS=false, as Go turns TLS on unless it is false) and logs it at startup; set CLICKHOUSE_HTTP_URL when the HTTP interface listens elsewhere. CH_ASYNC_INSERT, V2_MOVE_OVER and METRIC_ROLLUP_REPAIR behave as in Go. Use empty test databases. Each binary runs migrations at startup.

## Local Linux package

Run `DUCKDB_LIB_DIR=/usr/lib ./package.sh` after installing the dependencies for both optional builds. The script creates an unpacked directory and an archive in `target/packages`. An optional first argument selects a different output directory. In the unpacked directory, run `sha256sum --check SHA256SUMS`. The REVISION file records the source commit. The directory includes three independent servers, `traceway-server-sqlite`, `traceway-server-duckdb` and `traceway-server-pgch`, plus `traceway-runner`, `traceway` and `traceway-write`. Use the server that matches your storage pair. The archive requires compatible system libraries, including OpenSSL for the server, libduckdb for the DuckDB build and libpq for the PostgreSQL build. The local x86-64 build at 411a88c14a9c links libssl.so.4, libcrypto.so.4 and, where applicable, libduckdb.so and libpq.so.5. Rebuild on the target distribution if those versions differ. Browser execution also requires a configured Playwright installation. No Go server process is required.

## Self-monitoring

Set `MONITORING_TRACEWAY_URL` to a monitoring project token followed by `@` and its server origin. A legacy trailing report path is accepted. The Rust exporter sends OTLP request traces, startup logging and log ingestion counters. It batches exports on a five-second interval and attempts a bounded shutdown flush. This is a subset of the instrumentation in the Go server. Use a backend monitoring project.

## Object storage

The default is local storage under `./storage`. Set `STORAGE_TYPE=s3` with `S3_BUCKET` and `S3_REGION` to store artifacts remotely. Set both `S3_ACCESS_KEY` and `S3_SECRET_KEY` or provide `AWS_ACCESS_KEY_ID` and `AWS_SECRET_ACCESS_KEY` with an optional `AWS_SESSION_TOKEN`. Setting `S3_ENDPOINT` selects a path-style endpoint. Rust reads credentials at startup. The Go SDK's full credential provider chain and automatic credential renewal are still outside this implementation. Configure object lifetimes separately on the bucket.

## Verification

`./check.sh` builds the reference executables in a temporary directory, checks formatting and Clippy, runs Rust unit tests, then runs the same black-box suites on both servers and all four combinations of CLI implementation and server. Each combination exercises both read and write builds. A device approval uses a disposable account through the API. Restart tests stop one server and reopen its files with the other, including active metric alerts. The runner needs Bash, Go as specified by the original modules, Python 3.11+ and a writable executable temporary directory. Tests use synthetic data and local loopback. No external Traceway credentials are needed.

The final counts measure successful direct HTTP calls against literal registrations in `backend/app/controllers/routes.go`, excluding preflights. They exclude root handlers, calls made internally by the CLIs, background jobs and code paths within handlers. The inventory compares visible leaf commands in both help trees, excluding help and completion. A separate CLI test requires a successful workflow for every one of those commands. Neither measure establishes full compatibility. Use `--missing` to print the remaining names or `--report` to regenerate the [coverage inventory](PARITY.md). The optional `--require-coverage` flag fails the run while either inventory has gaps. It does not check all the semantics of a route or command. Keep the Go implementation available for comparison when adding coverage.

The chosen base commit has no LogQL. The extended audit uses the Go implementation at `c0f5c3392` for its 18 additional routes. The query comparison checks 148 instant, range and log-stream results. It compares unordered aggregate vectors by label set because Go iterates a map. Across 50 identical probes of one two-series query, Go placed info first 37 times and error first 13 times. Log stream order, values and timestamps remain significant. To run the standalone LogQL cases against a reference server, use the following commands.

```sh
export SERVER=/absolute/path/to/logql-server
python3 tests/log_compare.py "$SERVER" ./target/release/traceway-rust
for test in queries pipelines loki_fields log_templates; do
    python3 "tests/$test.py"
done
```

The standard runner tests LogQL on Rust and compares PromQL with the pinned Go server. Both Rust editions support `logs query --logql '{service_name="orders"} |= "Order"' --since 1h --limit 20`. The two LogQL CLI tests require a server with the Loki routes. The extra CLI comparison used a Go build from the separate local `traceway-logql-cli` checkout. It is not part of the pinned baseline.

| Inventory | Measured | Go total |
|---|---:|---:|
| Controller routes with successful direct tests on both SQLite servers | 290 | 290 |
| Read CLI commands with successful workflows | 64 | 64 |
| Write CLI commands with successful workflows | 116 | 116 |

The runner also executes the upstream CLI contract tests using a temporary Go overlay to start the Rust binaries on a SQLite snapshot of the Go fixtures. The SQLite runner compares 396 PromQL evaluations against Go. With PEER set, the DuckDB and PostgreSQL plus ClickHouse scripts run the same comparison on their own databases. The separate CLI comparison checks every long flag, invalid invocations, 48 read-only refusals, both tool catalogs and 952 invalid MCP calls. The successful tool tests invoke all 45 read tools and all 51 additions in the write edition. The terminal checks compare 25 invocations and exercise field selection separately. The inventory check passes with `--require-coverage`. Successful requests establish reachability. A controller can still differ in what it stores, the conditions under which it rejects a request, or the background work it triggers. A command that succeeds on a valid input can still differ in parsing, rendering, exit status or side effects for other inputs.

The Go baseline was retested with the default, telemetry_duckdb and transactional_pg plus telemetry_ch builds, both CLI editions and the separate CLI contract module. These are unit and integration suites for the reference. The scripted Rust comparisons are a smaller set. No paid agent evaluations or live notification providers were used. The HTTP and stdio MCP servers embed a compressed catalog of static discovery results from Go. Regenerate it with `CLI=/path/to/go/traceway WRITE_CLI=/path/to/go/traceway-write python3 tests/mcp_catalog.py`. Tool calls use Rust code.

### Browser monitors

`tests/runner.py` covers the protocol with synthetic results. `tests/browser.py` uses real Chromium and runs local pages. Provide a writable harness directory with the dependencies in `../docker/playwright/package.json` installed and a matching Playwright Chromium installation. The same directory is shared by the runner processes. Scripts are executable code. Use a disposable test host. The default automatic sandbox setting falls back to unisolated execution on hosts without working bubblewrap. For a deployment requiring sandboxing set `SYNTHETICS_BROWSER_SANDBOX=bwrap` and restrict outbound network access separately.

```sh
export SYNTHETICS_PLAYWRIGHT_DIR=/absolute/path/to/harness
./check.sh --report --missing --require-coverage
```

With the harness set, the script builds the reference runner and checks embedded execution on both servers plus all four remote runner/server pairs. For embedded checks set `SYNTHETICS_BROWSER_MODE=embedded` on a self-hosted server. For remote checks set `SYNTHETICS_BROWSER_MODE=remote` and `SYNTHETICS_RUNNER_SECRET` on the server. Give `traceway-runner` the same secret in `TRACEWAY_RUNNER_SECRET`, the server origin in `TRACEWAY_URL` and a unique `TRACEWAY_RUNNER_NAME`.

## In-place upgrades and replica crashes

`tests/upgrade.py` populates two projects through the Go HTTP API, stops Go and starts Rust twice with the same databases, local files and signing key. It checks Go-issued credentials, native and OTLP telemetry, source map symbolication, project isolation, monitors, notification rules, SDK settings, dashboards and post-mortems. Rust edits the Go dashboard and post-mortem, rotates a refresh token and writes more telemetry. The restart checks both generations of data and unchanged migration versions.

`check.sh` runs this against the checkout's Go server on SQLite. The DuckDB and PostgreSQL/ClickHouse suites run it when given a Go `PEER`. For an older schema, run the following from a checkout containing the `backend/v2.0.19` commit. The runner builds Go from that commit in a temporary directory. It needs the DuckDB CLI and the external database tools above, including `psql`.

```sh
archive=$(DUCKDB_LIB_DIR=/usr/lib ./package.sh | tail -1)
package=${archive%.tar.gz}
tests/upgrade.sh "$package"
```

With the current migrations, SQLite advances from 97 to 101, PostgreSQL from 177 to 183 and ClickHouse from 122 to 127. The embedded telemetry schemas are already current in this release. The test checks their migration histories and file identities. This covers a stopped-server upgrade.

`tests/pgch.sh` runs `tests/crash.py` against two Rust replicas and, with a Go peer, both mixed pairs. It kills one server with SIGKILL while a PostgreSQL trigger blocks an insert before commit. The survivor must accept a retry without duplicating the row, take over the dead replica's SLO shards after expiry and compute availability from its committed telemetry. A replacement must restore the 32/32 split. The database processes stay up throughout.

The default test waits for a survivor heartbeat, then ages only the dead owner's heartbeat and leases. Use this command with the unpacked package to wait for the full five-minute lease. Both modes accelerate stale worker cleanup after takeover.

```sh
SERVER="$package/traceway-server-pgch" TEST_REAL_LEASE=1 python3 tests/storage.py case crash.Crash
```

## What the tests cover

| Area | Workflows exercised | Further validation or implementation needed |
|---|---|---|
| Accounts | Registration, password reset and invitation emails via local SMTP, roles, project overrides, device and authorization code flows, refresh retries, personal tokens, local OIDC, setup approvals, preferences, agent auditing | Live providers, complete validation and throttling, cross-replica invalidation and races |
| Ingest | Native reports, OTLP traces, logs, metrics, profiles, distributions and exemplars, AI calls, sessions, visitor paths, remote configuration, replay reasons, bounded asynchronous uploads, signed S3 requests and capture progress | Durable cross-replica client dimension budgets, exact sampling and overload behavior, AWS role credentials and managed storage integration |
| Issues | Stack normalization, mobile grouping, JavaScript source maps, Android R8, iOS dSYM, Flutter DWARF, recorded clips, trace ownership, occurrence reads and archive | Full structured stacks, demangling, cache behavior and normalization across toolchains |
| Queries and dashboards | Prometheus and Loki HTTP APIs, selectors, range functions, subqueries, rollup resolution and bucket boundaries, native histogram rates and quantiles, field discovery, label functions, aggregations and pipelines, widget queries, imports, templates and signed embeds | Upstream language conformance, long-term retention transitions, all template functions, cancellation and memory bounds |
| Monitoring | HTTP, TCP, TLS and Playwright checks, GET and POST restart behavior, artifacts, incident and status page history, post-mortems, SLOs, graceful lease handoff and crash takeover, alert evaluations, grouped thresholds across restarts, SLO recovery, scheduling, escalation, signed webhooks, local SMTP and Slack-compatible delivery | Concurrent crash recovery during notification delivery, every rule transition and recovery, live provider delivery and retries |
| CLI and MCP | Both editions, profile separation, setup files, resource reads and writes, token refresh, stdio and HTTP sessions, tool discovery and invocation | Exhaustive argument, tool, output and error comparisons |
| Operations | Local Linux package, bundled UI and status domains, bootstrap, trusted proxies, body progress and admission, shutdown export, log caps, local file expiry, histogram compaction, three storage configurations, in-place Go upgrades and cross-runtime restarts | Go embedding API, database and task spans, full process telemetry, online migrations and repair jobs, production packaging |

Main database operations share one connection. SQLite telemetry uses one writer. DuckDB and ClickHouse use up to four additional connections for ordinary log batches. Several reads aggregate entire result sets in memory. The two databases commit independently, and a ClickHouse write can fail after another table has been written. The test runs use disposable data and local services. Keep production traffic on the existing deployment until the remaining differences have been resolved and the operational and security properties have been verified.
