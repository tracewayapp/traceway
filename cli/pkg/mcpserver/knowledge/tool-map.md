# CLI command to MCP tool map

The knowledge resources on this server already name the MCP tools. The `traceway` CLI and the skills installed for it use commands instead: every command maps 1:1 to an MCP tool with the same parameters (flags become snake_case params). Use this table to translate a command the user pastes or a CLI skill shows.

| CLI command | MCP tool |
|---|---|
| `traceway projects list` | `list_projects` |
| `traceway exceptions list` | `list_exceptions` |
| `traceway exceptions show <hash>` | `get_exception` |
| `traceway exceptions occurrence <id> --recorded-at <t>` | `get_exception_occurrence` |
| `traceway logs query` | `query_logs` |
| `traceway endpoints list` | `list_endpoints` |
| `traceway endpoints requests <endpoint>` | `list_endpoint_requests` |
| `traceway endpoints show <id> --recorded-at <t>` | `get_endpoint_request` |
| `traceway endpoints chart` | `endpoints_chart` |
| `traceway endpoints slow <endpoint>` | `get_slow_endpoint_config` |
| `traceway tasks show <id> --recorded-at <t>` | `get_task` |
| `traceway ai-traces show <id> --recorded-at <t>` | `get_ai_trace` |
| `traceway sessions list` | `list_sessions` |
| `traceway sessions show <id> [--started-at <t>]` | `get_session` |
| `traceway traces show <id> --recorded-at <t>` | `get_trace` |
| `traceway metrics query --name <n>` | `query_metrics` |
| `traceway pages list` / `pages show <id>` | `list_pages` / `get_page` |
| `traceway alerts list` | `list_notification_rules` |
| `traceway monitors list` / `monitors show <id>` | `list_checks` / `get_check` |
| `traceway status-pages list --organization N` | `list_status_pages` |
| `traceway slos list` / `slos show <id>` | `list_slos` / `get_slo` |
| `traceway slos preview --file F` / `slos series <id> --file F` | `preview_slo` / `get_slo_series` (the file's JSON object is the `data` param) |
| `traceway post-mortems list` / `post-mortems show <id>` | `list_post_mortems` / `get_post_mortem` |

Write server only (`traceway-write mcp`, or `/mcp/write` on the instance):

| CLI command | MCP tool |
|---|---|
| `traceway-write exceptions archive <hash> --yes` / `unarchive` | `archive_exceptions` / `unarchive_exceptions` |
| `traceway-write pages ack <id>` / `pages resolve <id>` | `acknowledge_page` / `resolve_page` |
| `traceway-write alerts enable <id>` / `alerts disable <id>` | `set_notification_rule_enabled` |
| `traceway-write alerts snooze <id> --minutes N` | `snooze_notification_rule` |
| `traceway-write monitors create --file F` / `update <id> --file F` / `delete <id>` | `create_check` / `update_check` / `delete_check` |
| `traceway-write monitors run <id>` | `run_check` |
| `traceway-write post-mortems create` / `update <id>` | `create_post_mortem` / `update_post_mortem` |
| `traceway-write endpoints mark-slow <endpoint>` | `set_slow_endpoint` |
| `traceway-write slos create --file F` / `update <id> --file F` / `delete <id>` | `create_slo` / `update_slo` / `delete_slo` |
| `traceway-write status-pages create --organization N --file F` / `update <id> --organization N --file F` / `delete <id> --organization N` | `create_status_page` / `update_status_page` / `delete_status_page` |

Flag translation: `--since/--from/--to` are `since`/`from`/`to`; `--page/--page-size` are `page`/`page_size`; `--recorded-at` is `recorded_at`; `--started-at` is `started_at`; `--min-severity` is `min_severity`; `--search-type` is `search_type`; `--order-by` is `order_by`; `--interval-minutes` is `interval_minutes`; `--metric-type` is `metric_type`.

Differences from the CLI:

- Project selection: tools take an optional `project_id` param and fall back to the CLI's current project. There is no `projects use` tool; the default is whatever `traceway projects use` set on the host machine.
- `metrics query` takes one metric per call. `query_metrics` takes a `queries` array. For a distribution percentile over the full window, use `--whole-range` in the CLI or `whole_range: true` in MCP.
- No confirmation gate: write tools execute immediately, so only call them on an explicit user request. The MCP client's own tool-approval flow is the confirmation. `--content-file` on the post-mortem commands becomes the `content_md` string param.
- Login, logout, and profile management are CLI-only (`traceway login` in a terminal); the MCP server uses the credentials stored by the CLI.
- Shell-piping recipes (`jq` filters) in the CLI skills describe CLI usage; with MCP tools, read the same fields from the structured tool result instead.

OpAMP collection (browser, Flutter, iOS, Android and React Native projects): `opamp rules list` maps to `list_sdk_config_rules`; `opamp preview --file client.json` maps to `preview_sdk_config`. These read saved rules and effective settings. Rule mutations require the separate write CLI/server and its write skill.

## Dashboard authoring

| CLI | MCP |
|---|---|
| `metrics discover [--name M --key K]` | `discover_metrics` |
| `dashboards list` | `list_dashboards` |
| `dashboards library` | `dashboard_library` |
| `dashboards export <id>` | `export_dashboard` |
| `traceway-write dashboards import --file F [--mode create\|upsert]` | `import_dashboards` (write only) |
| `traceway-write dashboards embed <id> [--timeframe T \| --from A --to B] [--tag k=v] [--expires-in-days N \| --expires-at T] [--theme light\|dark]` | `create_dashboard_embed` (write only) |
| `traceway-write tokens create --name N [--expires-in-days D]` | `create_read_token` (write only) |
| `traceway-write tokens list` | `list_personal_access_tokens` (write only) |

`dashboards validate --file F` is an offline CLI check; both import surfaces run the same validation before writing. For the chart-building workflow, read `traceway://knowledge/dashboard-building` on the write server. To share a dashboard or embed it in the user's own application, read `traceway://knowledge/dashboard-embedding`.
