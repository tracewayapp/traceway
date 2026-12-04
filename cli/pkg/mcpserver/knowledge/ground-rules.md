## Ground Rules (All Flows)

<!-- cli -->
- **Reads are safe**: any `list` / `show` / `query` subcommand may run freely; they never mutate server state.
- **This CLI is read only**: `traceway` has no mutating commands, and its login can only read. Changes (archiving issues, acknowledging pages, snoozing alerts, editing post-mortems) need the separate `traceway-write` CLI and the `traceway-write` skill. "Look at this error" means read it, never change it.
- **Output**: piped output defaults to JSON (table on a TTY). Prefer JSON + `jq`, and `--fields a,b,c` to trim responses. Keep `--page-size` at 10 to 20 for triage.
<!-- mcp -->
- **Reads are safe**: the read tools (`list_*`, `get_*`, `query_*`, `preview_*`, `discover_metrics`, `endpoints_chart`) never mutate server state.
- **The `/mcp` server is read only**: it has no mutating tools, whatever the credential. Changes (archiving issues, acknowledging pages, snoozing alerts, editing post-mortems) need the write server (`/mcp/write`) and the `traceway-write` skill. "Look at this error" means read it, never change it.
- **Output**: tool results are structured JSON. Keep `page_size` at 10 to 20 for triage.
<!-- end -->
- **Time windows**: always bound queries, default `--since 1h` for "now" questions, `--since 24h` otherwise. `--since` accepts `s`, `m`, `h`, lowercase `Nd` (no `1w`, no `7d2h`). Absolute windows via `--from` / `--to` (RFC3339).
<!-- cli -->
- **Exit codes**: 0 ok, 1 generic/API, 2 usage, 3 connection, 4 auth, 5 not found, 6 rate limited, 7 server 5xx. Errors emit `{"error":"<stable_id>","message":"...","hint":"...","exit_code":N}` on stderr; branch on the `error` field.
- On exit code 4 (auth), do not run `traceway login` yourself; switch to the Login flow and let the user enter credentials.
<!-- mcp -->
- **Errors**: a failed call returns `error=<stable_id>: <message>. Hint: <hint>`; branch on the id (`not_found`, `invalid_argument`, `forbidden`, `rate_limited`, ...). On `token_expired` or another auth error the connection's credential is no longer valid: ask the user to reconnect or re-approve this MCP server in their client, never for a password.
<!-- end -->
- **Never guess a fix**: if the telemetry does not explain the failure, do not change behaviour on a hunch. Add the instrumentation that would explain it next time, and say what is still unknown. See "When the evidence is not enough" in the Debug flow.
