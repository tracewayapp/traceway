# Traceway in Rust

This worktree contains a **partial, experimental port** of the standalone server and both CLI editions. The Go backend and CLI at `f11723ebc` remain the behavioral references. All Rust code lives under `rust/`. The server uses Axum with a choice of three storage configurations. The CLIs use Clap and reqwest. The binaries run independently of Go.

Start with [the behavior and edge-case catalog](BEHAVIOR.md) and [the measurements](BENCHMARKS.md), including [mixed traffic, large-batch ingest and overload](LOAD.md). Run `./check.sh --missing` to see which controller routes the HTTP tests have yet to reach and which Go commands are absent from Rust help.

## Build and run locally

Run these commands from `rust/` on Linux. The build needs a Rust 2024 toolchain and a C compiler for bundled SQLite, pkg-config, and OpenSSL headers for TCP monitors. The probe tests use the openssl command. Cargo embeds the existing SQL migrations from the sibling backend directory. Leave those files in place.

```sh
cargo build --release --workspace --locked
./target/release/traceway --help
./target/release/traceway-write --help

data=$(mktemp -d)
export JWT_SECRET=$(openssl rand -hex 32)
export PORTS=8082 SQLITE_PATH="$data/traceway.db"
./target/release/traceway-rust
```

The server listens on one IPv4 loopback port and creates separate application and telemetry databases. Keep the same signing key across restarts. Use disposable files. Starting the server applies migrations. Never open a live deployment's database or run two processes on the same pair of files.

The server provides an API only. For a manual trial, run the following in a second Bash terminal in `rust/`. This creates an isolated account and CLI profile. Registration requires an empty database. The login URL is explicit because the CLI defaults to the hosted service.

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

The external build needs libpq and Clang at build time. The test scripts need initdb, pg_ctl and clickhouse on PATH. The scripts start throwaway servers bound to loopback. For a manual trial set DB_TYPE=postgres and configure the database variables listed in [the environment reference](../dev-docs/environment.md), including CLICKHOUSE_HTTP_URL for Rust. The Rust client uses ClickHouse HTTP. The Go client uses the native TCP address. Use empty test databases. Each binary runs migrations at startup.

## Verification

`./check.sh` builds the reference executables in a temporary directory, checks formatting and Clippy, runs Rust unit tests, then runs the same black-box suites on both servers and all four combinations of CLI implementation and server. Each combination exercises both read and write builds. A device approval uses a disposable account through the API. Two extra tests stop one server and reopen its files with the other. The runner needs Bash, Go as specified by the original modules, Python 3.11+ and a writable executable temporary directory. Tests use synthetic data and local loopback. No external Traceway credentials are needed.

The final counts measure successful direct HTTP calls against literal registrations in `backend/app/controllers/routes.go`, excluding preflights. They exclude root handlers, calls made internally by the CLIs, background jobs and code paths within handlers. Command counts compare visible leaf commands in both help trees, excluding help and completion. Neither measure establishes full compatibility. Use `--missing` to print the remaining names or `--report` to regenerate the [coverage inventory](PARITY.md). The optional `--require-coverage` flag fails the run while either inventory has gaps. It does not check all the semantics of a route or command. Keep the Go implementation available for comparison when adding coverage.

The Go LogQL implementation lives on the separate local branch `logql` at `0a266b230`. The chosen base commit has no LogQL. Run `SERVER=/absolute/path/to/logql-server python3 tests/queries.py` to compare against that additional reference. The standard runner tests LogQL on Rust and compares PromQL with the pinned Go server. Both Rust editions support `logs query --logql '{service_name="orders"} |= "Order"' --since 1h --limit 20`. The two LogQL CLI tests require a server with the Loki routes. The extra CLI comparison used a Go build from the separate local `traceway-logql-cli` checkout. It is not part of the pinned baseline.

| Inventory | Measured | Go total |
|---|---:|---:|
| Controller routes with successful direct tests on both SQLite servers | 86 | 290 |
| Read CLI leaf commands present in help | 44 | 64 |
| Write CLI leaf commands present in help | 86 | 116 |

The verification run at `d3e24c41e` passed 245 test executions. That total includes six Rust unit tests, 156 SQLite and CLI scenarios, 48 DuckDB scenarios and 35 PostgreSQL with ClickHouse scenarios. Several cases repeat across binaries or storage configurations. The stricter inventory check exited with status 1. There are 204 controller routes without successful direct checks on both servers, 20 missing read commands and 30 missing write-edition commands.

The Go baseline was retested with the default, telemetry_duckdb and transactional_pg plus telemetry_ch builds, both CLI editions and the separate CLI contract module. These are unit and integration suites for the reference. The scripted Rust comparisons are a smaller set. No paid agent evaluations or live notification providers were used.

The additional mixed traffic suite in [LOAD.md](LOAD.md) runs alongside synthetic checks and local webhook delivery. `tests/runner.py` exercises remote browser job claims and submission using synthetic results. It does not run Playwright. The server accepts remote-mode browser checks with `SYNTHETICS_BROWSER_MODE=remote` and the operator's `SYNTHETICS_RUNNER_SECRET`. Keep that secret separate from dashboard and project credentials.

## Implementation status

| Area | Implemented and exercised in part | Known gaps include |
|---|---|---|
| Accounts | Registration, password login, device approval API, refresh rotation, personal tokens, preferences, project list and creation, organization member roles, agent opt-in and audit | Invitations, member removal, password recovery, SSO, authorization-code grants, broader administration |
| Telemetry | OTLP HTTP JSON and protobuf logs, spans and point metrics, legacy client batches, native session updates, local recording segments, raw span exports, grouped endpoints and tasks, span search, graphs, log filters, histograms and metric discovery | Full OTLP conversion and limits, distribution metrics, profiles, browser and mobile processing, AI traces, session reads, replay assembly and S3 |
| Query languages | Prometheus and Loki HTTP reads and widget queries, selectors, range functions, aggregations, binary operators and log pipelines | Full language semantics, subqueries, rollup planning, native histograms, all pipeline stages and templates, resource limits and cancellation |
| Issues | Stack normalization, mobile grouping, JavaScript source maps, Android R8 retracing, iOS dSYM and Flutter DWARF files, occurrence reads, archive and restore | Structured stacks, demangling, full path normalization, all recording links, cache and performance parity |
| Monitors and alerts | HTTP and TCP probes, TLS expiry, restricted targets, remote browser job claims and results, failure artifacts, incidents, uptime series, run history, new and regressed errors, state changes, signed webhooks, SMTP, Slack and delivery history | Embedded Playwright, a Rust runner executable, graceful handoff, other rule evaluators, SLOs, escalation policies and on-call workers. GitHub, Telegram and Pushover have request tests only |
| CLI | Login, logout, profiles, project selection, member list, logs including LogQL, metrics, exceptions, endpoint reads, alerting commands and offline validation. The write edition adds mutation commands | MCP, setup, dashboards, session and trace details, full flags, formatting and error parity. Some commands require routes currently present only on the Go server |
| Operations | Standalone Linux processes, loopback HTTP, ingest admission, SQLite, SQLite with DuckDB, PostgreSQL with ClickHouse | Embedded API, frontend hosting, dashboard management, remote SDK configuration, self-monitoring, retention, multi-instance operation, production packaging and hardening |

The server serializes access through one connection per database. Some queries aggregate in memory, and the two databases commit independently. ClickHouse batches can fail after another table has been written. A successful response may omit data that Go would process. Keep production traffic on the existing deployment until missing functionality, operational limits and security behavior have been verified.
