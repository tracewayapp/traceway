# Traceway in Rust (experimental)

An implementation of the Traceway backend, the Playwright runner and both CLI editions in Rust. It serves the same HTTP API and dashboard as the Go backend, reads the same environment variables and works on the same databases, so a deployment can be moved to it and back.

**It is experimental.** The Go backend in [`../backend`](../backend) is the product: features and fixes go there first, and it says what a feature does. It does not say how this server is built, and [a few answers differ on purpose](BEHAVIOR.md#where-this-server-differs-from-go). Use the Rust backend to try it, keep a backup of the databases, and read [what the tests cover](#what-the-tests-cover) first.

| | |
|---|---|
| Docker image | [`traceway-rust-experimental`](#docker-image) |
| Running from source | [Build and run locally](#build-and-run-locally) |
| PostgreSQL + ClickHouse, DuckDB | [Other storage builds](#other-storage-builds) |
| One file for a server without libpq and OpenSSL | [Static build](#static-build) |
| Extending in Rust (e.g. Traceway Cloud as a single Rust binary) | [Extensions](#extensions) |

All Rust code lives in this directory. The server uses Axum, the CLIs Clap and reqwest. No binary here starts or needs a Go process.

Further reading: [behavior and edge cases](BEHAVIOR.md), [measurements](BENCHMARKS.md), and [mixed traffic, large batches and overload](LOAD.md).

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

The external build needs libpq and Clang at build time. The test scripts need initdb, pg_ctl and clickhouse on PATH. The scripts start throwaway servers bound to loopback. For a manual trial set DB_TYPE=postgres and configure the database variables listed in [the environment reference](../dev-docs/environment.md). The Rust client uses ClickHouse HTTP, the Go client the native TCP address. Both insert blocks of columns (`Native`), the format that costs ClickHouse least. Without CLICKHOUSE_HTTP_URL, Rust derives the HTTP address from Go's CLICKHOUSE_SERVER host and CLICKHOUSE_TLS (http://host:8123, or https://host:8443 unless CLICKHOUSE_TLS=false, as Go turns TLS on unless it is false) and logs it at startup; set CLICKHOUSE_HTTP_URL when the HTTP interface listens elsewhere. CH_ASYNC_INSERT, V2_MOVE_OVER and METRIC_ROLLUP_REPAIR behave as in Go. Use empty test databases for a fresh installation. See [in-place upgrades](#in-place-upgrades-and-replica-crashes) before switching an existing database.

## Static build

`static-build/build.sh <aarch64|x86_64> OUT` writes a `pgch` server that needs nothing from the host it runs on, for either architecture from either one. It links against musl with mimalloc as the allocator, and builds OpenSSL and libpq from pinned, checksummed sources; the first run takes several minutes, later ones reuse them. It needs Rust, Python 3 with venv, libclang, perl, make, curl, bison and flex. Certificates are read from the host's usual places (`/etc/ssl`, `/etc/pki/tls`, or `SSL_CERT_FILE`). `TRACEWAY_FRONTEND_DIR` embeds another build of the dashboard than the committed one.

## Extensions

`traceway-rust` is a library crate (`traceway_rust::run(Extensions)`) that exposes the same extension points as the Go backend in-process, so an embedding application such as Traceway Cloud compiles into one single Rust binary (`../traceway-cloud/cloud-rust`).

| Extension point in Go | In `traceway_rust::Extensions` (`src/ext/`) |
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

Set `MONITORING_TRACEWAY_URL` to a monitoring project token followed by `@` and its server origin. A missing scheme becomes http for local hosts and https otherwise, and a trailing `/api/report`, `/api/otel` or `/api` is dropped. An invalid value logs `WARNING: self-monitoring is off: ...`. Use a backend monitoring project.

Traces, logs and metrics go out as gzipped OTLP/HTTP protobuf every five seconds or every 512 items. The resource takes its name from `OTEL_SERVICE_NAME`, then `OTEL_RESOURCE_ATTRIBUTES`, then the short hostname. A request that carries the monitoring token is never traced, which prevents an export loop.

- **Requests** are server spans with OpenTelemetry's HTTP attributes. A route with `:token` reports the route as its path. An incoming `traceparent` names the trace whether or not it is sampled. OpAMP and runner polls, `GET /mcp`, static files and unknown paths are not traced. An event stream gets `traceway.is_stream`. A 5xx has error status and, when an internal error caused it, an `exception` event with its message and frames. The span ends when the body has been sent.
- **Steps** of a handler are child spans such as `loading logs` or `promql query`. `tests/self_monitoring_spans.json` lists them by route.
- **Statements** are client spans named `{operation} {table}`, under a request or task and never under an ingest route. Consecutive identical statements of a transaction fold into one span with `db.operation.batch.size`.
- **Background work** runs as tasks: `outbox.drain`, `oncall.escalate`, `notifications.evaluate`, `synthetics.schedule`, `slo.compute`, `captureprogress.record` and `retention.*`. A pass that found nothing to do is dropped with its statements unless it failed.
- **Errors** read `<step>: <cause>`. Their frames name the functions of this crate with file and line, because the release build includes line tables. Every panic is reported.
- **Log lines** are printed as `YYYY/MM/DD HH:MM:SS [tracewaybackend] ...` and exported with a severity from their prefix. Lines that carry a secret, such as generated bootstrap tokens and emails that are only logged, are printed but never exported.
- **Metrics** have the names, tags and kinds of the Go server's `traceway.*` metrics, except those of caches this server does not have. The Go runtime's `go.*` metrics are replaced by `process.*` and `tokio.runtime.*`.

On SIGTERM, new uploads get a 503 with retry advice while accepted requests, recording uploads and extension usage finish. That may take 25 seconds (`SHUTDOWN_TIMEOUT_SECONDS`), so give the supervisor longer, for example `docker stop --time 35`. A forced kill can lose what is still buffered.

`traceway-runner` reports in the same way when `TRACEWAY_RUNNER_MONITORING` is set, under the runner's name. Each claimed run is a `browser_run` task with `check_id`, `run_id` and `status`. Start and report failures become exceptions, process metrics are reported, and buffered data is flushed on SIGTERM.

## Object storage

The default is local storage under `./storage`. Set `STORAGE_TYPE=s3` with `S3_BUCKET` and `S3_REGION` to store artifacts remotely. Set both `S3_ACCESS_KEY` and `S3_SECRET_KEY`, or leave them out for the AWS SDK's order: the environment, a web identity token, the shared credentials file, then the role of the container or the EC2 instance. Temporary credentials are renewed before they end. Setting `S3_ENDPOINT` selects a path-style endpoint. Configure object lifetimes separately on the bucket.

## Verification

`./check.sh` checks formatting and Clippy, runs the unit tests, builds the server and both CLIs, and runs the black-box suites in [tests](tests/) against them on SQLite. The suites speak HTTP to a server started on empty files, with synthetic data and local services only. They state what this server must do and do not need a Go server. Run one alone with `SERVER=target/release/traceway-rust python3 tests/issues.py`.

Some checks do need the Go build, which `check.sh` therefore makes first:

- `tests/upgrade.py`, and the runs with `RESTART`, move a database between the two servers.
- `tests/prom_compare.py` compares 396 PromQL evaluations.
- `tests/cli_surface.py`, `tests/mcp_inputs.py` and `tests/mcp_texts.py` compare the commands, flags, tools and texts of the CLIs and MCP servers.

It needs Python 3.11+, Go, and a writable temporary directory that may hold executables. The other two storage builds have their own scripts, see [Other storage builds](#other-storage-builds). No external account, live notification provider or paid agent run is involved.

The CLIs and MCP servers embed the skills, prompts and tool descriptions of the Go CLI. After those change, regenerate them with `CLI=/path/to/go/traceway WRITE_CLI=/path/to/go/traceway-write python3 tests/mcp_catalog.py`.

### Browser monitors

`tests/runner.py` covers the protocol with synthetic results. `tests/browser.py` uses real Chromium and runs local pages. Provide a writable harness directory with the dependencies in `../docker/playwright/package.json` installed and a matching Playwright Chromium installation. The same directory is shared by the runner processes. Scripts are executable code. Use a disposable test host. The default automatic sandbox setting falls back to unisolated execution on hosts without working bubblewrap. For a deployment requiring sandboxing set `SYNTHETICS_BROWSER_SANDBOX=bwrap` and restrict outbound network access separately.

```sh
export SYNTHETICS_PLAYWRIGHT_DIR=/absolute/path/to/harness
./check.sh
```

With the harness set, the script checks embedded execution, and remote execution with this runner and with Go's. For embedded checks set `SYNTHETICS_BROWSER_MODE=embedded` on a self-hosted server. For remote checks set `SYNTHETICS_BROWSER_MODE=remote` and `SYNTHETICS_RUNNER_SECRET` on the server. Give `traceway-runner` the same secret in `TRACEWAY_RUNNER_SECRET`, the server origin in `TRACEWAY_URL` and a unique `TRACEWAY_RUNNER_NAME`.

## In-place upgrades and replica crashes

`tests/upgrade.py` populates two projects through the Go HTTP API, stops Go and starts Rust twice with the same databases, local files and signing key. It checks Go-issued credentials, native and OTLP telemetry, source map symbolication, project isolation, monitors, notification rules, SDK settings, dashboards and post-mortems. Rust edits the Go dashboard and post-mortem, rotates a refresh token and writes more telemetry. The restart checks both generations of data and unchanged migration versions.

`check.sh` runs this against the checkout's Go server on SQLite. The DuckDB and PostgreSQL/ClickHouse suites run it when given a Go `PEER`. For older schemas, run the following from a checkout containing the `backend/v2.0.19` and `backend/v2.1.21` commits. The runner builds both releases in temporary directories, plus a Go fallback from this checkout. It needs the DuckDB CLI and the external database tools above, including `psql`.

```sh
archive=$(DUCKDB_LIB_DIR=/usr/lib ./package.sh | tail -1)
package=${archive%.tar.gz}
tests/upgrade.sh "$package"
```

The tests stop each process before switching binaries. They return to Go, ingest another log, create a token, then reopen Rust to read both generations of writes. The two embedded releases open the upgraded databases directly (SQLite 97 or 101 to 103, unchanged telemetry schemas). A release before 103 knows no personal filters and shows them to the whole project. Preserve both database files, their journal files and the blob directory. The embedded images use `/data`. The external image uses Go Minimal's `/app/storage`. Keep any explicit `STORAGE_PATH`, S3 settings and signing key unchanged.

**Switching PostgreSQL and ClickHouse.** Go refuses a ledger newer than the migrations in that executable. Keep a Go build from the same commit, test it on a copy of the migrated stores, and retain it separately across releases. Read PostgreSQL's `SELECT version, dirty FROM schema_migrations` and ClickHouse's `SELECT version, dirty FROM schema_migrations ORDER BY sequence DESC LIMIT 1`. Check extension ledgers too.

- Fresh stores initialize at PostgreSQL 188 and ClickHouse 127. Go v2.2.0 is at the same versions, so a store it has opened can be switched in both directions with that release.
- On an older schema, such as 183 / 127 (Go v2.1.21) or 177 / 122 (Go v2.0.19), the original executable can only be used before migrating. Rust refuses the cutover with both histories intact. First quiesce all writers, take a coordinated backup of both stores and blobs, and rehearse a restore. Stage the matching Go binary to advance and verify the schema before switching to Rust. Alternatively, for an offline Rust migration, set `RUST_ALLOW_SCHEMA_UPGRADE=true` for one start, then remove it and prove that the matched Go binary opens those stores. Keep production traffic off until both binaries pass read/write checks.
- On DuckDB, a Go server that was stopped twice during a checkpoint leaves a log that its DuckDB 1.5 reads and DuckDB 2.0 here refuses as corrupt (`WAL cannot contain more than one checkpoint marker`). No row is lost. Start the Go server once more, stop it after a minute, and start Rust again. Rust servers do not leave such a log.
- Rust checks ClickHouse over HTTP before changing PostgreSQL. Core and extension changes commit together after ClickHouse succeeds. ClickHouse DDL itself is not transactional. A dirty migration needs database recovery before either process can restart. Never force a ledger backwards or clear a dirty flag to start a binary.
- For rollback, drain traffic, stop Rust gracefully and start the verified Go binary with the same stores and its native ClickHouse address. Confirm login, old and new telemetry, recording readback and a new write. After accepting writes, restoring a pre-cutover backup would lose data. Reconcile those writes before any disaster restore.

`tests/pgch.sh` runs `tests/crash.py` against two Rust replicas and, with a Go peer, both mixed pairs. It kills one server with SIGKILL while a PostgreSQL trigger blocks an insert before commit. The survivor must accept a retry without duplicating the row, take over the dead replica's SLO shards after expiry and compute availability from its committed telemetry. A replacement must restore the 32/32 split. The database processes stay up throughout.

With a Go peer it also runs `Mixed` in `tests/sso.py`: an SSO sign-in started on one server is finished on the other, in both directions, with both running and after a switch in place. A pending sign-in is stored in Go's format (`src/services/sso/pending.rs`), so `JWT_SECRET` and `OAUTH_SESSION_SECRET` must be the same on both.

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
| Queries and dashboards | Prometheus and Loki HTTP APIs, selectors, range functions, subqueries, rollup resolution and bucket boundaries, native histogram rates and quantiles, field discovery, label functions, aggregations and pipelines, widget queries, imports, templates and signed embeds, logs, traces and service maps across the projects of an organization | Upstream language conformance, long-term retention transitions, all template functions, cancellation and memory bounds |
| Monitoring | HTTP, TCP, TLS and Playwright checks, GET and POST restart behavior, artifacts, incident and status page history, post-mortems, SLOs, graceful lease handoff and crash takeover, alert evaluations, grouped thresholds across restarts, SLO recovery, scheduling, escalation, signed webhooks with their own `Host`, refused and retried deliveries, local SMTP and Slack-compatible delivery | Concurrent crash recovery during notification delivery, every rule transition and recovery, live provider delivery and retries |
| CLI and MCP | Both editions, profile separation, setup files, resource reads and writes, token refresh, stdio and HTTP sessions, tool discovery and invocation | Exhaustive argument, tool, output and error comparisons |
| Extensions | An embedding Rust application (`examples/ext_example.rs`): its migrations, routes, limits, ingest permissions, usage reports, transactional registration hooks, alert hooks, and SSE streaming | Other applications than the example and Traceway Cloud |
| Operations | Docker images, static build, local Linux package, bundled UI and status domains, bootstrap, trusted proxies, body progress and admission, self-monitoring requests, handler spans, statements, tasks, exceptions, logs and metrics on the server and the runner, shutdown export, log caps, local file expiry, giving disk space back after retention, histogram compaction, three storage configurations, in-place Go upgrades and cross-runtime restarts | The self-monitoring metrics without a Rust counterpart, online migrations and repair jobs |

On SQLite, writes to the main database share one connection, as they do in Go. On PostgreSQL a server opens at most the 25 sessions Go's pool does: 8 for requests and workers that write, 11 for read-only requests and 6 for what an upload looks up about its project. A lock that somebody else holds therefore delays only who needs it. A writer gives up on a lock after three seconds (`lock_timeout`): the request answers 500 with retry advice, and a worker tries again on its next tick. What a transaction checks before it writes, such as a limit or whether a name is taken, holds because it first locks the organization, project, user or row it decides about. Each session prepares a statement the second time it runs it and keeps the 100 it used last, up to about 6 MB of PostgreSQL's memory per session, so that PostgreSQL does not plan it on every request. Within a transaction, one that reads whole rows (`SELECT *`) is sent as text, because a migration by another server would make PostgreSQL refuse the prepared one and end the transaction. SQLite telemetry uses one writer. DuckDB stores uploads through up to four connections side by side when they only append rows: log records without events, metrics without cumulative distributions, and spans without an exception. An upload that updates rows, or that depends on what the one before it left, goes through a single connection in order. The two databases commit independently, and a ClickHouse write can fail after another table has been written. Statistics are computed in the database, with two exceptions that need memory for what they read: endpoint and task lists on SQLite hold the durations of one group at a time, and the AI lists on SQLite and DuckDB hold every group before they cut the page. A latency rule leaves out event streams, which the Go server counts. The test runs use disposable data and local services: no run here has carried production traffic.
