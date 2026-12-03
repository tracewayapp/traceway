## Resolving Dashboard URLs

Users paste dashboard URLs (`https://<instance>/<route>`) as references in any flow. Resolve by route family:

| URL path | Identifies | How to fetch it |
|---|---|---|
| `/issues/<hash>` and `/issues/<hash>/events` | Exception group (hash = 16 hex chars) | `traceway exceptions show <hash>` |
| `/issues/<hash>/<occurrenceId>` (UUID) | One occurrence within the group | `traceway exceptions occurrence <occurrenceId> --recorded-at <t>` where `t` is the URL's `?t=` param. Direct and fast; also returns the occurrence's `sessionId` and session recording. No URL? get `recordedAt` from `traceway exceptions show <hash>` occurrences |
| `/endpoints/<endpoint>` | Endpoint group; the segment is the URL-encoded endpoint name (`GET%20%2Fapi%2Fusers%2F%3Aid` is `GET /api/users/:id`) | Decode it, then `traceway endpoints list --search "<decoded name>"` (the group has no id; `endpoints show` is for one request, see the next row) |
| `/endpoints/<endpoint>/<endpointId>` | One request (transaction) of that endpoint | `traceway endpoints show <endpointId> --recorded-at <t>` (`t` = the URL's `?t=` param). Returns the request, its span waterfall, and any linked exception/messages |
<!-- cli -->
| `/tasks/<task>` | Background task group | No CLI for the group; for one run use the next row |
<!-- mcp -->
| `/tasks/<task>` | Background task group | No tool reads the group; for one run use the next row |
<!-- end -->
| `/tasks/<task>/<taskId>` | Single task run | `traceway tasks show <taskId> --recorded-at <t>` (`t` = the URL's `?t=` param) |
<!-- cli -->
| `/sessions/<sessionId>` | Session (the exceptions that fired during it; replay stays dashboard-only) | `traceway sessions show <sessionId> --started-at <t>`. The URL has no `?t=`; use the session's start, the URL's `from=`, or a linked occurrence's `recordedAt` (it falls inside the window). Without any of them, leave `--started-at` out: the CLI looks the start up among the last 30 days' sessions. Occurrences reference sessions via their `sessionId` |
<!-- mcp -->
| `/sessions/<sessionId>` | Session (the exceptions that fired during it; replay stays dashboard-only) | `traceway sessions show <sessionId> --started-at <t>`. The URL has no `?t=`; use the session's start, the URL's `from=`, or a linked occurrence's `recordedAt` (it falls inside the window). Without any of them, leave `--started-at` out: the server looks the start up among the last 30 days' sessions. Occurrences reference sessions via their `sessionId` |
<!-- end -->
<!-- cli -->
| `/ai-traces/<traceName>` | AI trace group | No CLI for the group; for one trace use the next row |
<!-- mcp -->
| `/ai-traces/<traceName>` | AI trace group | No tool reads the group; for one trace use the next row |
<!-- end -->
| `/ai-traces/<traceName>/<traceId>` | Single AI trace | `traceway ai-traces show <aiTraceId> --recorded-at <t>` (the UUID in the URL, not a 32 hex trace id) (`t` = the URL's `?t=` param); returns token/cost stats + the conversation |
<!-- cli -->
| `/logs` | Logs page. Its filters are URL params: `service=`, `minSeverity=`, `traceId=`, `spanId=`, `scopeName=`, `body=` (exact body), `search=` with `searchType=` (`body` by default, `service` or `trace`), and repeated `attr=<scope>.<key><op><value>` (`scope` is `resource`, `scope` or `log`; `op` is `=`, `!=`, `~=` contains, `!~=` not contains, `?=` key exists or `!?=` key does not exist, the last two with no value; in the key, `%3D` is `=`, `%25` is `%`, and `%21`, `%7E`, `%3F` are `!`, `~`, `?`). `chart=<scope>.<key>` with `chartView=distribution` and `chartAgg=` is an attribute chart, dashboard only | `traceway logs query` with `--service` (exact, from `service=`), `--min-severity`, `--trace-id` (from `traceId=` or a `searchType=trace` search) and `--search` (a body search). The CLI has no span, scope, exact-body, attribute or service-substring filter, so check those against the returned records |
<!-- mcp -->
| `/logs` | Logs page. Its filters are URL params: `service=`, `minSeverity=`, `traceId=`, `spanId=`, `scopeName=`, `body=` (exact body), `search=` with `searchType=` (`body` by default, `service` or `trace`), and repeated `attr=<scope>.<key><op><value>` (`scope` is `resource`, `scope` or `log`; `op` is `=`, `!=`, `~=` contains, `!~=` not contains, `?=` key exists or `!?=` key does not exist, the last two with no value; in the key, `%3D` is `=`, `%25` is `%`, and `%21`, `%7E`, `%3F` are `!`, `~`, `?`). `chart=<scope>.<key>` with `chartView=distribution` and `chartAgg=` is an attribute chart, dashboard only | `query_logs` with `service_name` (exact, from `service=`), `min_severity`, `trace_id` (from `traceId=` or a `searchType=trace` search) and `search` (a body search). The tool has no span, scope, exact-body, attribute or service-substring filter, so check those against the returned records |
<!-- end -->
<!-- cli -->
| `/issues`, `/endpoints`, `/metrics`, `/` | List and dashboard pages | The matching `list` / `query` command |
<!-- mcp -->
| `/issues`, `/endpoints`, `/metrics`, `/` | List and dashboard pages | The matching list or query tool |
<!-- end -->

**Time window**: most dashboard URLs carry `?preset=<p>` or `?from=<iso>&to=<iso>` (sticky across pages); honor them instead of the default window.

<!-- cli -->
- `preset` values `5m 30m 60m 3h 6h 12h 24h 3d 7d` map directly to `--since`; the CLI has no month unit, so map `1M` to `--since 30d` and `3M` to `--since 90d`.
<!-- mcp -->
- `preset` values `5m 30m 60m 3h 6h 12h 24h 3d 7d` map directly to `--since`; there is no month unit, so map `1M` to `--since 30d` and `3M` to `--since 90d`.
<!-- end -->
<!-- cli -->
- `from`/`to` are ISO timestamps; pass via `--from`/`--to`, appending `Z` (or the correct offset) when missing, since the CLI requires RFC3339.
<!-- mcp -->
- `from`/`to` are ISO timestamps; pass via `--from`/`--to`, appending `Z` (or the correct offset) when missing, since the tools require RFC3339.
<!-- end -->
- No time params means the page was on its default; pick `--since` per the ground rules.

<!-- cli -->
`preset`/`from`/`to` set the *window* for list/group views. Detail URLs additionally carry **`?t=<iso>`**, the single record's timestamp, URL-encoded. That `t` value is exactly what the by-id commands need as `--recorded-at` (or `--started-at` for sessions). See "Fast by-id lookups" next.
<!-- mcp -->
`preset`/`from`/`to` set the *window* for list/group views. Detail URLs additionally carry **`?t=<iso>`**, the single record's timestamp, URL-encoded. That `t` value is exactly what the by-id tools need as `--recorded-at` (or `--started-at` for sessions). See `traceway://knowledge/timestamps`.
<!-- end -->
