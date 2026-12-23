# Traceway in Rust (experimental)

An implementation of the Traceway backend, the Playwright runner and both CLI editions in Rust. It serves the same HTTP API and dashboard as the Go backend, reads the same environment variables and works on the same databases, so a deployment can be moved to it and back.

**It is experimental.** The Go backend in [`../backend`](../backend) is the product and the reference: features and fixes go there first, and where the two differ, Go is right. Use the Rust backend to try it, keep a backup of the databases, and read [what the tests cover](#what-the-tests-cover) first.

| | |
|---|---|
| Docker image | [`traceway-rust-experimental`](#docker-image) |
| Running from source | [Build and run locally](#build-and-run-locally) |
| PostgreSQL + ClickHouse, DuckDB | [Other storage builds](#other-storage-builds) |
| One file for a server without libpq and OpenSSL | [Static build](#static-build) |
| Extending in Rust (e.g. Traceway Cloud as a single Rust binary) | [Extensions](#extensions) |

All Rust code lives in this directory. The server uses Axum, the CLIs Clap and reqwest. No binary here starts or needs a Go process.

Start with [the behavior and edge-case catalog](BEHAVIOR.md) and [the measurements](BENCHMARKS.md), including [mixed traffic, large-batch ingest and overload](LOAD.md). Run `./check.sh --require-coverage --missing` to detect regressions in the route and command inventories.

## Audit and source size

[The endpoint checklist](ENDPOINTS.md) covers the API, preflights, OAuth discovery, MCP, static routes and fallback. [The middleware audit](MIDDLEWARE.md) describes the checks and open questions. [Load measurements](LOAD.md) include 503 counts and database readback. A route check covers the listed cases. 

Run `./audit.sh` with the Go and Rust toolchains and test dependencies installed. This builds disposable SQLite servers with query tracing, runs the shared suites, compares ingestion and query results, and regenerates the endpoint checklist. The probes only record route templates, statuses and schema table names. Release builds exclude the probes. Set `SYNTHETICS_PLAYWRIGHT_DIR` as described below to include the optional browser cases.

Run `python3 tests/loc.py` to count physical source lines, including comments and blanks. Both backend counts include the runner. Rust includes the build script. Neither includes the CLI, generated build outputs, SQL migrations, bundled assets or Python tests. Rust test lines count trailing test modules. The black-box suite is in [tests](tests/).

| Backend source | Implementation | Language-native tests | Standalone tools | Total |
|---|---:|---:|---:|---:|
| Go, this commit | 117,735 | 63,664 | 806 | 182,205 |
| Rust | 75,329 | 4,426 | 0 | 79,755 |

## Docker image

`traceway-rust-experimental` holds the server and the embedded dashboard. The tag names the storage.

| Tag | Main database | Telemetry |
|---|---|---|
| `sqlite`, `latest` | SQLite | SQLite |
| `duckdb` | SQLite | DuckDB |
| `pgch` | PostgreSQL | ClickHouse |

```sh
docker run -d --name traceway-rust -p 8082:8082 -v traceway-rust:/data \
  -e JWT_SECRET="$(openssl rand -hex 32)" \
  ghcr.io/tracewayapp/traceway-rust-experimental:duckdb
```

Keep the secret: a new one signs everybody out. `/data` holds the databases and stored files. `pgch` needs the `POSTGRES_*` and `CLICKHOUSE_*` variables of [the environment reference](../dev-docs/environment.md) instead of a database volume, and ClickHouse's HTTP port reachable.

To build it yourself, from the repository's root:

```sh
docker build -f Dockerfile.rust-experimental --build-arg STORAGE=duckdb -t traceway-rust-experimental:duckdb .
python3 backend-rust/tests/image.py traceway-rust-experimental:duckdb duckdb
```

The second command starts the image as a user would and checks sign-up, ingest, reads, the dashboard and a restart. The published images come from the `Release Rust Experimental Images` workflow, which runs the same check before it moves a tag.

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

An answer of 500 or above prints one line with the method, the route, the status, the time it took and the cause. Failures in the background print as `ERROR:` lines, or are exported when [self-monitoring](#self-monitoring) is on. There is no line per request, which the Go server prints.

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
cargo build --release --locked -p traceway-rust --features pgch --example ext_example
cp target/release/traceway-rust "$lab/rust-pgch"
SERVER="$lab/rust-pgch" PEER="$lab/go-pgch" EXTENSION_BIN="target/release/examples/ext_example" tests/pgch.sh
```

The DuckDB build needs a local DuckDB shared library. Adjust DUCKDB_LIB_DIR for its installation. Tests here used DuckDB 2.0.1 with the file format pinned to v1.5.0 for the Go reader. The configuration database stays in SQLite.

The external build needs libpq and Clang at build time. The test scripts need initdb, pg_ctl and clickhouse on PATH. The scripts start throwaway servers bound to loopback. For a manual trial set DB_TYPE=postgres and configure the database variables listed in [the environment reference](../dev-docs/environment.md). The Rust client uses ClickHouse HTTP, the Go client the native TCP address. Without CLICKHOUSE_HTTP_URL, Rust derives the HTTP address from Go's CLICKHOUSE_SERVER host and CLICKHOUSE_TLS (http://host:8123, or https://host:8443 unless CLICKHOUSE_TLS=false, as Go turns TLS on unless it is false) and logs it at startup; set CLICKHOUSE_HTTP_URL when the HTTP interface listens elsewhere. CH_ASYNC_INSERT, V2_MOVE_OVER and METRIC_ROLLUP_REPAIR behave as in Go. Use empty test databases for a fresh installation. See [in-place upgrades](#in-place-upgrades-and-replica-crashes) before switching an existing database.

## Static build

`static-build/build.sh <aarch64|x86_64> OUT` writes a `pgch` server that needs nothing from the host it runs on, for either architecture from either one. It links against musl with mimalloc as the allocator, and builds OpenSSL and libpq from pinned, checksummed sources; the first run takes several minutes, later ones reuse them. It needs Rust, Python 3 with venv, libclang, perl, make, curl, bison and flex. Certificates are read from the host's usual places (`/etc/ssl`, `/etc/pki/tls`, or `SSL_CERT_FILE`). `TRACEWAY_FRONTEND_DIR` embeds another build of the dashboard than the committed one.

## Extensions

`traceway-rust` is a library crate (`traceway_rust::run(Extensions)`) that exposes the same extension points as the Go backend in-process, so an embedding application such as Traceway Cloud compiles into one single Rust binary (`../traceway-cloud/cloud-rust`).

| Extension point in Go | In `traceway_rust::Extensions` (`src/ext.rs`) |
|---|---|
| `controllers.ExtensionRoutes` | `route`: async handler for every `/api/*` request and `OPTIONS` not matched by core |
| `hooks.RegisterIngestPermissionHook` | `ingest_permission`: called directly in-process on every ingest |
| `ProjectLimitHook`, `MemberLimitHook`, `CheckLimitHook`, `OrganizationLimitHook` | `project_limit`, `member_limit`, `check_limit`, `organization_limit`: called inside the database transaction |
| `hooks.RegisterReportHook` | `report`: called directly in-process after ingest commits |
| `PostRegistrationHooks`, `PostRegistrationRequestHooks` | `post_registration`: called inside the registration/org-create transaction with the request cookies |
| `hooks.RegisterAlertHook` | `alert`: called inside the alert notification transaction |
| `migrations.ExtensionPostgresMigrations` | `pg_migrations`: applied under PostgreSQL's advisory lock in their own `schema_migrations_*` table |
| `cmd.PostStartupHooks` | `post_startup` (and `shutdown` for clean `SIGTERM` flush) |

`tests/extensions.py` exercises `examples/ext_example.rs` on PostgreSQL + ClickHouse.

## Local Linux package

Run `DUCKDB_LIB_DIR=/usr/lib ./package.sh` after installing the dependencies for both optional builds. The script creates an unpacked directory and an archive in `target/packages`. An optional first argument selects a different output directory. In the unpacked directory, run `sha256sum --check SHA256SUMS`. The REVISION file records the source commit. The directory includes three independent servers, `traceway-server-sqlite`, `traceway-server-duckdb` and `traceway-server-pgch`, plus `traceway-runner`, `traceway` and `traceway-write`. Use the server that matches your storage pair. The archive requires compatible system libraries, including OpenSSL for the server, libduckdb for the DuckDB build and libpq for the PostgreSQL build. The local x86-64 build at 411a88c14a9c links libssl.so.4, libcrypto.so.4 and, where applicable, libduckdb.so and libpq.so.5. Rebuild on the target distribution if those versions differ. Browser execution also requires a configured Playwright installation. No Go server process is required.

## Self-monitoring

Set `MONITORING_TRACEWAY_URL` to a monitoring project token followed by `@` and its server origin. The string is parsed as Go parses it: a missing scheme becomes http for local hosts and https otherwise, and a trailing `/api/report`, `/api/otel` or `/api` is dropped. An invalid string logs `WARNING: self-monitoring is off: ...` and monitoring stays off. Use a backend monitoring project.

What is sent matches the Go server. Exports are gzipped OTLP/HTTP protobuf posted with the bearer token to `/api/otel/v1/traces`, `/logs` and `/metrics`, every five seconds or every 512 items. The resource carries `service.name` (from `OTEL_SERVICE_NAME`, then `OTEL_RESOURCE_ATTRIBUTES`, then the short hostname) and the `telemetry.sdk.*` keys. Attributes come from `OTEL_RESOURCE_ATTRIBUTES` as Go reads them: a malformed entry is skipped and values are percent-decoded. A request carrying the monitoring token is never traced, which prevents an export loop.

- Request spans use otelgin's scope, name, server kind and attributes (`server.address`, `http.request.method`, `url.scheme`, `server.port`, the peer and client addresses, `user_agent.original`, `url.path`, `network.protocol.version`, `http.route`, `http.response.body.size` and `http.response.status_code`). A route with `:token` reports the route as its path. An incoming `traceparent` names the trace even when its sampled flag is clear. Opamp polls, runner polls, `GET /mcp`, static files and unknown paths are not traced. An event stream gets `traceway.is_stream`. A 5xx has error status. When an internal error caused it, the span also gets Go's `Error #01:` status message, `error.type`, and an `exception` event with the message and frames from where the error was created. The span ends when the body has been sent and `http.response.body.size` counts the bytes the handler wrote, an event stream included. As in Go, no answer below 500 carries an exception event: Go's handlers abort with an error only for a 500, or for a 503 when an ingest store failure is transient.
- Handler child spans follow Go's `traceway.StartSpan` calls with the same names, attributes and nesting. They cover the log, span, endpoint, task, issue, session, dashboard, metric, discovery, Loki, Prometheus, organization overview and source map handlers, and the native report's `report.*` spans. `promql query`, `logql metric query` and the `query promql`/`query logql` widget spans carry the engine's `query` attribute (`EVAL <expression>`). Ingest requests carry `project_id`, `organization_id`, the `ingest.body.*` attributes and the per-table `ingest.<table>.*` timings.
- A process panic hook reports every panic as an exception: on the current request or task span, or else on a root `exception` span. On a request it also logs `ERROR: panic recovered: ...`. The previous hook still prints the panic message.
- Statement spans are client spans named `{operation} {table}` with `db.system.name`, `db.namespace`, `db.operation.name`, `db.query.text` and `db.collection.name`. They come from SQLite (sqlite3 trace and error log hooks), DuckDB (a wrapped connection) and PostgreSQL and ClickHouse (the store). Statements appear only under a request or task span and never under an ingest route. Inside a transaction, consecutive identical statements fold into one span with `db.operation.batch.size`. A failed statement sets the error status only.
- Background ticks are consumer root spans with Go's task names: `outbox.drain`, `oncall.escalate`, `notifications.evaluate`, `synthetics.schedule`, `slo.compute`, `captureprogress.record`, `retention.telemetry` or `retention.histograms`, `retention.log_cap`, `retention.recordings`, `retention.profile_archives`, `retention.synthetics_artifacts`, `retention.oauth_sessions`, `retention.auth_tokens`, `retention.notification_outbox` and `retention.metric_rollup_repair`. A tick that found nothing to do is dropped together with its statements unless it failed. A busy task releases its spans after 64. Worker failures are exceptions with frames, attached to the task when there is one.
- Go's log lines (startup, migrations, workers, listeners, systemd, bootstrap, backfills, email and rollup repair) are printed as `YYYY/MM/DD HH:MM:SS [tracewaybackend] ...`. They are also exported with Go's severities: ERROR, FATAL and FAILED prefixes export as 17, WARN prefixes as 13 and the rest as 9. Records are linked to the current request or task. Lines that carry secrets, such as generated bootstrap tokens and log-only emails, are printed but never exported. A startup configuration failure exports a FATAL record before exit.
- The `traceway.*` metrics keep Go's names, tags and kinds: last-value gauges, per-interval maxima (`traceway.ingest.request.duration_ms`, `traceway.ingest.batch.*`, `traceway.admission.*`, `traceway.ingest.body.network_ms` and `traceway.ingest.prefetch.budget_used_pcnt`) and delta counters (`traceway.ingest.requests`, `batches`, `rows`, `logs.*`, `healthchecks_dropped`, `body_rejected`, `oversized_discarded` and `prefetch.skipped`). The operational reporters run on Go's 10, 30 and 60 second schedules. `traceway.proc.cpu_pcnt` divides by the CPUs available to the process, which follows a container limit as Go's GOMAXPROCS does. The Go runtime metrics (`go.*`) have the following Rust replacements in the scope `github.com/tracewayapp/traceway/backend-rust/runtime`: `process.cpu.time` and `tokio.runtime.workers.busy_time` (seconds, delta), and `process.memory.usage` and `process.memory.virtual` (By). The scope also reports `process.thread.count`, `tokio.runtime.workers`, `tokio.runtime.tasks.alive`, `tokio.runtime.queue.depth` and `tokio.runtime.blocking.in_flight`.
- On SIGTERM, new customer uploads receive 503 with retry advice. Accepted requests finish, then recording uploads, metadata and extension usage drain. Self-monitoring exports halfway through the shutdown budget when handoffs are still running and once more before exit. Go and Rust allow up to 25 seconds by default (`SHUTDOWN_TIMEOUT_SECONDS`). Give the supervisor a longer stop timeout, for example `docker stop --time 35`. Wait for pending uploads before stopping writers. A forced kill or unavailable store can still lose buffered work.

`traceway-runner` reports in the same way when `TRACEWAY_RUNNER_MONITORING` is set, under the runner's name. Each claimed run is a `browser_run` task with `check_id`, `run_id` and `status`. Start and report failures become exceptions, process metrics are reported, and buffered data is flushed on SIGTERM.

Exception messages use Go's wording. Driver errors read as Go's drivers write them, for example `SQL logic error: no such table: x (1)`, `pq: relation "x" does not exist` and `code: 60, message: ...`. On the read and ingest paths, the handler's context comes first, for example `failed to list saved filters: ...` and `error loading logs: ...`. Frames carry files and lines because the release build includes line tables. The link compresses them (`--compress-debug-sections=zlib` in `build.rs`), which brings the server from about 116 MB to about 83 MB, against about 67 MB without line tables. Split debuginfo would remove them from the binary, and the frames would lose their files and lines.

Remaining differences are as follows.
- Frames name Rust functions by their last path segment, with closures written `{closure}`.
- Handlers outside the read and ingest paths above report Rust's error text without Go's context prefix. A ClickHouse message is cut at 400 characters.
- Rust writes a native report's rows as it converts the frames. The `report.insert.*` spans therefore carry the write time of each kind, laid after the conversion span, which ends where the writes start. The DuckDB log list reads its count and page under one `logs.fetch_and_count` span.
- A DuckDB statement span runs from preparation until the statement is dropped. A SQLite statement that fails to prepare is reported on the database the thread locked last. The SQLite telemetry log line reports one connection.
- Some Go metrics have no Rust counterpart:
  - `traceway.cache.projects.entries` and `traceway.cache.metric_registry.entries`: Rust keeps no in-memory project cache or set of registered metric names, and reads both from the database.
  - The source map `warmup_*` and `disk.*` metrics: Rust builds an index at the first lookup instead of after the upload, and keeps indexes in memory whatever `SOURCEMAP_CACHE_TYPE` says.
  - `traceway.ch.pool.*`: ClickHouse is reached over HTTP through a client whose pool does not report its connections.
  - `traceway.ingest.rate_limited`: it is emitted only when an embedding application registers an ingest permission hook, which the standalone Go server never does either.

## Object storage

The default is local storage under `./storage`. Set `STORAGE_TYPE=s3` with `S3_BUCKET` and `S3_REGION` to store artifacts remotely. Set both `S3_ACCESS_KEY` and `S3_SECRET_KEY`, or leave them out for the AWS SDK's order: the environment, a web identity token, the shared credentials file, then the role of the container or the EC2 instance. Temporary credentials are renewed before they end. Setting `S3_ENDPOINT` selects a path-style endpoint. Configure object lifetimes separately on the bucket.

## Verification

`./check.sh` builds the reference executables in a temporary directory, checks formatting and Clippy, runs Rust unit tests, then runs the same black-box suites on both servers and all four combinations of CLI implementation and server. Each combination exercises both read and write builds. A device approval uses a disposable account through the API. Restart tests stop one server and reopen its files with the other, including active metric alerts. The runner needs Bash, Go as specified by the original modules, Python 3.11+ and a writable executable temporary directory. Tests use synthetic data and local loopback. No external Traceway credentials are needed.

The final counts measure successful direct HTTP calls against literal registrations in `backend/app/controllers/routes.go`, excluding preflights. They exclude root handlers, calls made internally by the CLIs, background jobs and code paths within handlers. The inventory compares visible leaf commands in both help trees, excluding help and completion. A separate CLI test requires a successful workflow for every one of those commands. Neither measure establishes full compatibility. Use `--missing` to print the remaining names or `--report` to regenerate the [coverage inventory](PARITY.md). The optional `--require-coverage` flag fails the run while either inventory has gaps. It does not check all the semantics of a route or command. Keep the Go implementation available for comparison when adding coverage.

The Go reference serves the Loki API, so the audit compares those routes directly. The query comparison checks 148 instant, range and log-stream results. It compares unordered aggregate vectors by label set because Go iterates a map. Across 50 identical probes of one two-series query, Go placed info first 37 times and error first 13 times. Log stream order, values and timestamps remain significant. To run the standalone LogQL cases against a reference server, use the following commands.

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
| Controller routes with successful direct tests on both SQLite servers | 309 | 309 |
| Read CLI commands with successful workflows | 66 | 66 |
| Write CLI commands with successful workflows | 121 | 121 |

The runner also executes the upstream CLI contract tests using a temporary Go overlay to start the Rust binaries on a SQLite snapshot of the Go fixtures. The SQLite runner compares 396 PromQL evaluations against Go. With PEER set, the DuckDB and PostgreSQL plus ClickHouse scripts run the same comparison on their own databases. The separate CLI comparison checks every long flag, invalid invocations, 51 read-only refusals, both tool catalogs and 1,814 invalid MCP calls. The successful tool tests invoke all 46 read tools and all 54 additions in the write edition. The terminal checks compare 25 invocations and exercise field selection separately. The inventory check passes with `--require-coverage`. Successful requests establish reachability. A controller can still differ in what it stores, the conditions under which it rejects a request, or the background work it triggers. A command that succeeds on a valid input can still differ in parsing, rendering, exit status or side effects for other inputs.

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

`check.sh` runs this against the checkout's Go server on SQLite. The DuckDB and PostgreSQL/ClickHouse suites run it when given a Go `PEER`. For older schemas, run the following from a checkout containing the `backend/v2.0.19` and `backend/v2.1.21` commits. The runner builds both releases in temporary directories, plus a Go fallback from this checkout. It needs the DuckDB CLI and the external database tools above, including `psql`.

```sh
archive=$(DUCKDB_LIB_DIR=/usr/lib ./package.sh | tail -1)
package=${archive%.tar.gz}
tests/upgrade.sh "$package"
```

The tests stop each process before switching binaries. They return to Go, ingest another log, create a token, then reopen Rust to read both generations of writes. The two embedded releases open the upgraded databases directly (SQLite 97 or 101 to 102, unchanged telemetry schemas). Preserve both database files, their journal files and the blob directory. The embedded images use `/data`. The external image uses Go Minimal's `/app/storage`. Keep any explicit `STORAGE_PATH`, S3 settings and signing key unchanged.

**Switching PostgreSQL and ClickHouse.** Go refuses a ledger newer than the migrations in that executable. Keep a Go build from the same commit, test it on a copy of the migrated stores, and retain it separately across releases. Read PostgreSQL's `SELECT version, dirty FROM schema_migrations` and ClickHouse's `SELECT version, dirty FROM schema_migrations ORDER BY sequence DESC LIMIT 1`. Check extension ledgers too.

- Fresh stores initialize at PostgreSQL 184 and ClickHouse 127. On 183 / 127, Rust defers the optional PostgreSQL index 184 so Go v2.1.21 can restart directly. Applying 184 with a newer Go build or an explicit upgrade ends that older binary's rollback window.
- At 177 / 122 (Go v2.0.19), the original executable can only be used before migrating. Rust refuses the cutover with both histories intact. First quiesce all writers, take a coordinated backup of both stores and blobs, and rehearse a restore. Stage the matching Go binary to advance and verify the schema before switching to Rust. Alternatively, for an offline Rust migration, set `RUST_ALLOW_SCHEMA_UPGRADE=true` for one start, then remove it and prove that the matched Go binary opens those stores. Keep production traffic off until both binaries pass read/write checks.
- Rust checks ClickHouse over HTTP before changing PostgreSQL. Core and extension changes commit together after ClickHouse succeeds. ClickHouse DDL itself is not transactional. A dirty migration needs database recovery before either process can restart. Never force a ledger backwards or clear a dirty flag to start a binary.
- For rollback, drain traffic, stop Rust gracefully and start the verified Go binary with the same stores and its native ClickHouse address. Confirm login, old and new telemetry, recording readback and a new write. After accepting writes, restoring a pre-cutover backup would lose data. Reconcile those writes before any disaster restore.

`tests/pgch.sh` runs `tests/crash.py` against two Rust replicas and, with a Go peer, both mixed pairs. It kills one server with SIGKILL while a PostgreSQL trigger blocks an insert before commit. The survivor must accept a retry without duplicating the row, take over the dead replica's SLO shards after expiry and compute availability from its committed telemetry. A replacement must restore the 32/32 split. The database processes stay up throughout.

With a Go peer it also runs `Mixed` in `tests/sso.py`: an SSO sign-in started on one server is finished on the other, in both directions, with both running and after a switch in place. A pending sign-in is stored in Go's format (`src/sso/pending.rs`), so `JWT_SECRET` and `OAUTH_SESSION_SECRET` must be the same on both.

The default test waits for a survivor heartbeat, then ages only the dead owner's heartbeat and leases. Use this command with the unpacked package to wait for the full five-minute lease. Both modes accelerate stale worker cleanup after takeover.

```sh
SERVER="$package/traceway-server-pgch" TEST_REAL_LEASE=1 python3 tests/storage.py case crash.Crash
```

## What the tests cover

| Area | Workflows exercised | Further validation or implementation needed |
|---|---|---|
| Accounts | Registration, password reset and invitation emails via local SMTP, roles, project overrides, device and authorization code flows, refresh retries, personal tokens, local OIDC, setup approvals, preferences, agent auditing | Live providers, complete validation and throttling, cross-replica invalidation and races |
| Ingest | Native reports, OTLP traces, logs, metrics, profiles, distributions and exemplars, AI calls, sessions, visitor paths, remote configuration, replay reasons, bounded asynchronous uploads, signed S3 requests and capture progress | Exact sampling and overload behavior, managed storage integration |
| Issues | Stack normalization, mobile grouping, JavaScript source maps, Android R8, iOS dSYM, Flutter DWARF, recorded clips, trace ownership, occurrence reads and archive | Full structured stacks, demangling, cache behavior and normalization across toolchains |
| Queries and dashboards | Prometheus and Loki HTTP APIs, selectors, range functions, subqueries, rollup resolution and bucket boundaries, native histogram rates and quantiles, field discovery, label functions, aggregations and pipelines, widget queries, imports, templates and signed embeds | Upstream language conformance, long-term retention transitions, all template functions, cancellation and memory bounds |
| Monitoring | HTTP, TCP, TLS and Playwright checks, GET and POST restart behavior, artifacts, incident and status page history, post-mortems, SLOs, graceful lease handoff and crash takeover, alert evaluations, grouped thresholds across restarts, SLO recovery, scheduling, escalation, signed webhooks, local SMTP and Slack-compatible delivery | Concurrent crash recovery during notification delivery, every rule transition and recovery, live provider delivery and retries |
| CLI and MCP | Both editions, profile separation, setup files, resource reads and writes, token refresh, stdio and HTTP sessions, tool discovery and invocation | Exhaustive argument, tool, output and error comparisons |
| Extensions | An embedding Rust application (`examples/ext_example.rs`): its migrations, routes, limits, ingest permissions, usage reports, transactional registration hooks, alert hooks, and SSE streaming | Other applications than the example and Traceway Cloud |
| Operations | Docker images, static build, local Linux package, bundled UI and status domains, bootstrap, trusted proxies, body progress and admission, self-monitoring requests, handler spans, statements, tasks, exceptions, logs and metrics on the server and the runner, shutdown export, log caps, local file expiry, histogram compaction, three storage configurations, in-place Go upgrades and cross-runtime restarts | The self-monitoring metrics without a Rust counterpart, online migrations and repair jobs |

Main database writes share one connection, as they do on SQLite in Go. On PostgreSQL every read-only request takes one of 18 read-only sessions, and what an upload looks up about its project takes one of 6 more, so a server opens at most the 25 connections Go's pool does. A lock that another session holds therefore delays every write of the process, where Go delays only the request that needs it, so a serving process gives up on a lock after three seconds (`lock_timeout`): that request answers 500 and a worker tries again on its next tick. SQLite telemetry uses one writer. The two databases commit independently, and a ClickHouse write can fail after another table has been written. Statistics are computed in the database, with two exceptions that need memory for what they read: endpoint and task lists on SQLite hold the durations of one group at a time, and the AI lists on SQLite and DuckDB hold every group before they cut the page. A latency rule leaves out event streams, which the Go server counts. The test runs use disposable data and local services: no run here has carried production traffic.
