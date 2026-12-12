# Traceway in Rust

This worktree contains a **partial, experimental port** of the standalone server and both CLI editions. The Go backend and CLI at `f11723ebc` remain the behavioral references. All Rust code lives under `rust/`. The server uses Axum and bundled SQLite. The CLIs use Clap and reqwest. The binaries run independently of Go.

Start with [the behavior and edge-case catalog](BEHAVIOR.md) and [the measurements](BENCHMARKS.md). Run `./check.sh --missing` to see which controller routes the HTTP tests have yet to reach and which Go commands are absent from Rust help.

## Build and run locally

Run these commands from `rust/` on Linux. The build needs a Rust 2024 toolchain and a C compiler for bundled SQLite. Cargo embeds the existing SQL migrations from the sibling backend directory. Leave those files in place.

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

## Verification

`./check.sh` builds the reference executables in a temporary directory, checks formatting and Clippy, runs Rust unit tests, then runs the same black-box suites on both servers and all four combinations of CLI implementation and server. Each combination exercises both read and write builds. A device approval uses a disposable account through the API. Two extra tests stop one server and reopen its files with the other. The runner needs Bash, Go as specified by the original modules, Python 3.11+ and a writable executable temporary directory. Tests use synthetic data and local loopback. No external Traceway credentials are needed.

The final counts measure successful direct HTTP calls against literal registrations in `backend/app/controllers/routes.go`, excluding preflights. They exclude root handlers, calls made internally by the CLIs, background jobs and code paths within handlers. Command counts compare visible leaf commands in both help trees, excluding help and completion. Neither measure establishes full compatibility. The optional `--missing` flag prints the remaining names. Keep the Go implementation available for comparison when adding coverage.

At `d7abee6dc`, 28 server scenarios ran on each backend, ten CLI scenarios ran on each of four pairings, and two cross-runtime restarts passed. These 98 executions repeat shared scenarios. Two Rust unit tests also passed.

| Inventory at this revision | Measured | Go total |
|---|---:|---:|
| Controller routes with successful direct tests on both backends | 50 | 290 |
| Read CLI leaf commands present in help | 16 | 64 |
| Write CLI leaf commands present in help | 21 | 116 |

## What works and what remains

| Area | Included in the experimental port | Remaining work includes |
|---|---|---|
| Accounts and access | Registration, password login, device approval API, refresh rotation, personal tokens, preferences, project list and creation, organization member roles, agent opt-in and audit | Invitations, member removal, password recovery, SSO, authorization-code grants, broader organization and project administration |
| Telemetry | OTLP HTTP JSON and protobuf for logs, spans and point metrics, gzip, individual span exports, grouped endpoints and tasks, span search, graphs, log filters and histograms, metric discovery and point queries | Full OTLP conversion and limits, distribution metrics, PromQL, profiles, native SDK ingestion, browser and mobile processing, AI traces, sessions, replay and source maps |
| Issues | Plain-text stack grouping, messages, occurrence reads, archive and restore, cancellation of queued notifications for resolved issue pages | Symbolication, structured stacks, mobile crash fingerprints, linked trace and recording detail, alert generation |
| CLI | Login, logout, profiles, project selection, member list, logs, metrics, exceptions and endpoint reads. Write edition adds archive, restore, slow thresholds and personal token creation/listing | Most command families, MCP, setup, completion, interactive password prompts, prefix resolution, complete flags, help, formatting and error parity |
| Deployment | Standalone Linux processes, two SQLite files, loopback HTTP | PostgreSQL, ClickHouse, DuckDB, embedded library, frontend hosting, remote runner, dashboards, alerting, monitoring, on-call workers, retention, backpressure, self-monitoring, packaging and production validation |

SQLite uses one mutex-protected connection per file. Some analytics aggregate in memory, and the two databases commit independently. Device login needs a separate approval UI or an API client. Unsupported requests may fail or omit data that Go would process. Keep production traffic on the existing deployment until the missing functionality, operational limits and security behavior have been verified.
