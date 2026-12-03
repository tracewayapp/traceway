---
name: traceway
<!-- cli -->
description: 'Operate a Traceway observability instance through the traceway CLI: log in, query exceptions, logs, endpoints, and metrics, investigate browser RUM and release regressions, and debug production issues down to root cause. Use when the user invokes /traceway with a subcommand, e.g. "/traceway login", "/traceway debug issue HASH", "/traceway what''s broken in prod", or whenever they want to investigate errors, crashes, slowness, or logs from an app monitored by Traceway.'
<!-- mcp -->
description: 'Investigate a Traceway observability instance through the tools of its MCP server: query exceptions, logs, endpoints, sessions, traces and metrics, investigate browser RUM and release regressions, and debug production issues down to root cause. Use when the user invokes the traceway skill with a request such as "debug issue HASH", "perf GET /api/checkout" or "what''s broken in prod", or whenever they want to investigate errors, crashes, slowness, or logs from an app monitored by Traceway.'
<!-- end -->
---

# Traceway

<!-- cli -->
Drive a Traceway instance from the terminal with the `traceway` CLI. The first word of the argument decides the flow:

| Invocation | Flow |
|---|---|
| `/traceway login` | **Login**: install the CLI if missing, authenticate, select a project |
| `/traceway debug <issue ref or bug description>` | **Debug**: resolve the issue and investigate to root cause |
| `/traceway perf <endpoint or symptom>` | **Performance**: diagnose latency/slowness to root cause against a checklist of common bottlenecks |
| `/traceway <anything else>` | **Query**: answer the observability question with CLI reads |
| `/traceway` (no argument) | Ask what they want: log in, debug an issue, or run a query |

> The CLI is under active development. If a flag documented here does not appear in `traceway <command> --help`, trust the binary.
> If a `traceway` MCP server is connected, prefer its tools over shelling out to the CLI: they wrap the same API with the same semantics, and this skill's knowledge is available as its resources. The server is this same binary (`traceway mcp`).
> This skill only reads. To change anything (archive issues, acknowledge or resolve pages, snooze alerts, run monitors, write post-mortems, create or change SLOs, change remote SDK config rules), the user installs the separate `traceway-write` CLI and the `traceway-write` skill.
> When the user asks how a part of Traceway works (schedules, escalation, status pages, alert rules, impact score and the rest), use the `traceway-learn` skill. It is the full product guide.

{{include "ground-rules.md"}}

{{include "url-resolution.md"}}

{{include "timestamps.md"}}

{{include "notifications.md"}}

## Flow: Login

### 1. Check for an existing install

```bash
traceway version
```

If it prints a version, skip to authentication.

### 2. Install if missing

On POSIX systems (Linux, macOS), use the install script:

```bash
curl -fsSL https://cli.tracewayapp.com/install.sh | sh
```

If the script cannot be used, install manually: prebuilt binaries are on the [tracewayapp/traceway releases page](https://github.com/tracewayapp/traceway/releases) under `cli/vX.Y.Z` tags (the latest release may be a Backend release, so filter for CLI tags):

```bash
OS=$(uname -s | tr '[:upper:]' '[:lower:]')
ARCH=$(uname -m); [ "$ARCH" = "aarch64" ] && ARCH=arm64
URL=$(curl -s "https://api.github.com/repos/tracewayapp/traceway/releases?per_page=20" \
  | grep -o "https://[^\"]*traceway_[^\"]*_${OS}_${ARCH}\.tar\.gz" | head -1)
TMP=$(mktemp -d)
curl -sL "$URL" | tar -xz -C "$TMP"
install -m 755 "$TMP/traceway" ~/.local/bin/traceway && rm -rf "$TMP"
```

Make sure `~/.local/bin` is on `PATH` (or install to `/usr/local/bin`). Fallback, build from source (requires Go):

```bash
git clone https://github.com/tracewayapp/traceway && cd traceway/cli
go build -o bin/traceway ./cmd/traceway && install -m 755 bin/traceway ~/.local/bin/traceway
```

Verify with `traceway version`.

### 3. Authenticate

Login prompts for the password interactively, so ask the user to run it themselves (in Claude Code, suggest typing `! traceway login --url https://<instance>` so the output lands in the session):

```bash
traceway login --url https://<traceway-instance>
```

Non-interactive alternative when the password is in a secret store (never echo a password into the command line or shell history):

```bash
printf '%s' "$TRACEWAY_PASSWORD" | traceway login --url https://<instance> --username you@example.com --password-stdin
```

Multiple instances or accounts coexist via profiles: `traceway login --url ... --profile work`, then `traceway profiles list` / `traceway profiles use work`.

### 4. Select a project and smoke-check

```bash
traceway projects list
traceway projects use <project-id>
traceway exceptions list --since 24h
```

The selected project is used implicitly by all subsequent commands.

{{include "debug-flow.md"}}

{{include "performance-flow.md"}}

## Browser RUM investigations

For Web Vitals, frontend release regressions, affected users or slow browser journeys, read [rum.md](rum.md) first. It covers distributions, segments, SLOs, session exemplars and the current CLI/MCP limitations. Do not route a browser experience question solely through backend endpoint latency.

<!-- mcp -->
Investigate the Traceway instance this MCP server is connected to, with its tools. The connection is already authenticated, so there is nothing to install or log in to. The first word of the argument decides the flow:

| Argument | Flow |
|---|---|
| `debug <issue ref or bug description>` | **Debug**: read `traceway://knowledge/debug-flow` and follow it to root cause |
| `perf <endpoint or symptom>` | **Performance**: read `traceway://knowledge/performance`, the investigation loop and the bottleneck checklist, and follow it |
| A pasted alert notification | Read `traceway://knowledge/notifications`, then debug or investigate what it reports |
| Anything else | **Query**: answer the observability question with the read tools (below) |
| No argument | Ask what they want: debug an issue, investigate slowness, or run a query |

- A pasted dashboard URL: `traceway://knowledge/url-resolution` maps each route to its tool and time window. By-id tools need the record's timestamp; `traceway://knowledge/timestamps` says where to find it.
- Browser experience (Web Vitals, frontend release regressions, affected users, slow browser journeys): read `traceway://knowledge/learn/rum` first. Do not route it only through backend endpoint latency.
- The read server (`/mcp`) only reads. Changes (archive issues, acknowledge or resolve pages, snooze alerts, run monitors, write post-mortems, create or change SLOs, change remote SDK config rules) need the write server (`/mcp/write`) and its `traceway-write` skill.
- How a part of Traceway works (schedules, escalation, status pages, alert rules, impact score and the rest): the `traceway-learn` skill.
- A `token_expired` or other authentication error means this connection's credential no longer works. The error carries a hint that names the fix for how this server was started: follow it. For a remote server that is re-approving the Traceway MCP server in the client (in Claude Code, `/mcp`). Never ask for a password.

<!-- end -->
## Flow: Query

<!-- cli -->
For free-form requests ("what's broken in prod?", "is /api/checkout slow?", "show errors for service X"), use the read commands directly. Backend latency or slowness routes to the Performance flow above; browser experience routes to the RUM reference.

### Command reference

| Command | Purpose |
|---|---|
| `traceway projects {list,use}` | List or select the active project |
| `traceway exceptions list` | Grouped exceptions; `--search`, `--search-type text\|regex`, `--order-by lastSeen\|firstSeen\|count`, `--include-archived` |
| `traceway exceptions show <hash>` | One group: full stack trace + occurrences |
| `traceway exceptions occurrence <id> --recorded-at <t>` | One occurrence by id (fast): full detail + `sessionId` + recording |
| `traceway logs query` | Logs; `--search` (`--search-type body\|attribute`), `--service`, `--min-severity <n>`, `--trace-id` |
| `traceway endpoints list` | Per-endpoint p50/p95/p99 and counts; `--search`, `--order-by impact\|count\|p95\|lastSeen` |
| `traceway endpoints chart` | Latency over time for the top endpoints; `--metric-type total_time\|p50\|p95\|p99`, `--interval-minutes`. Use to find when latency changed |
| `traceway endpoints slow <endpoint>` | Whether an operator marked this endpoint slow: `{offsetMs, reason}`. `offsetMs 0` = not marked. The offset is the accepted-latency baseline |
| `traceway endpoints show <id> --recorded-at <t>` | One request by id: span waterfall + linked errors |
| `traceway tasks show <id> --recorded-at <t>` | One background task run by id |
| `traceway ai-traces show <id> --recorded-at <t>` | One AI trace by id + its conversation |
| `traceway sessions list` | Sessions that started in the window (default 1h): id, start, duration, version, replay, user; `--search` (session id, client IP, an attribute value such as a user id), `--order-by startedAt\|duration` |
| `traceway sessions show <id> [--started-at <t>]` | One session by id + the exceptions that fired in it; without `--started-at` the start is looked up among the last 30 days |
| `traceway traces show <id> --recorded-at <t>` | Distributed trace: every service node sharing the id |
| `traceway metrics query --name <metric>` | Time series; `--aggregation`, `--tag`, `--group-by`, `--interval-minutes` |
| `traceway pages list` / `pages show <id>` | On-call pages; `--status active\|open\|acknowledged\|resolved` |
| `traceway alerts list` | Alert rules: type, enabled, snoozed until |
| `traceway monitors list` / `monitors show <id>` | Uptime monitors, their status and incidents |
| `traceway slos list` / `slos show <id>` | Service level objectives: definition, `status` (`ok`, `breached`, `no_data`), `currentSli` (percent), `budgetRemaining`, `burnRate1h`/`burnRate6h`; a disabled SLO is paused; `show` adds the alert rules that read the SLO |
| `traceway slos series <id> --file range.json` | `good` and `total` per bucket for `{"fromDate", "toDate"}` (RFC 3339, at most 91 days, optional `intervalMinutes`) |
| `traceway slos preview --file slo.json` | What an SLO definition `{"sliKind", "sliConfig"}` would measure over the last 24h (`good`, `total`, `sli`), without saving |
| `traceway post-mortems list` / `post-mortems show <id>` | Post-mortem documents; `--search`, `--tag` |
| `traceway opamp rules list` | Browser, Flutter, Android, iOS and React Native projects only: the remote SDK config (OpAMP) rules in order, with conditions, settings and `updatedAt`. Later matching rules win |
| `traceway opamp preview --file client.json` | The settings document the saved rules give a client described by `{"attributes":{...},"instanceUid":"..."}` (`--file -` reads stdin): matched rules and captures, plan limits applied, config hash. Not proof that a client applied it |
| `traceway profiles {list,use}`, `login`, `logout`, `version` | Profile and session management |

The by-id `show`/`occurrence` commands take their id from a dashboard URL, a notification, or an `exceptions show` occurrence — and **require** the record's timestamp (`--recorded-at`; for `sessions show`, `--started-at` is optional but saves a lookup); see "Fast by-id lookups" above.

Not implemented yet (do not fabricate flags; point the user at the web UI): `list` verbs for `tasks` / `ai-traces` / `traces` (only by-id `show` exists for those), and `metrics list`. Metric discovery is available as `metrics discover`.

<!-- mcp -->
For free-form requests ("what's broken in prod?", "is /api/checkout slow?", "show errors for service X"), call the read tools directly. Backend latency or slowness routes to the Performance flow; browser experience routes to `traceway://knowledge/learn/rum`.

Tasks, AI traces and distributed traces have by-id tools only (`get_task`, `get_ai_trace`, `get_trace`); their lists are dashboard pages, so point the user there. Discover metric names with `discover_metrics`.

<!-- end -->
{{include "query-recipes.md"}}
