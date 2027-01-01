# Learn Traceway

Traceway collects OpenTelemetry data from backends and SDK data from browser and mobile apps. Use it to investigate errors, slow requests, user sessions and AI costs, monitor availability and coordinate incident response.

<!-- cli -->
This guide explains every part of the product: what each page shows, the terms it uses, how teams are meant to use it, and how an agent reads or changes it through the `traceway` CLI or the MCP server.
<!-- mcp -->
This guide explains every part of the product: what each page shows, the terms it uses, how teams are meant to use it, and how an agent reads or changes it through the MCP server.
<!-- end -->

## How to use this guide

<!-- cli -->
- Answer "how does X work", "where do I find X" and "what does X mean" from the topic files below. Read only the one or two the question needs.
<!-- mcp -->
- Answer "how does X work", "where do I find X" and "what does X mean" from the topic resources below. Read only the one or two the question needs.
<!-- end -->
- Quote the exact names the dashboard uses (page and tab names, buttons, rule types), so the user can find them.
- When the user wants live data, switch to the `traceway` skill (or the MCP tools): it holds the debugging and performance playbooks.
<!-- cli -->
- When the user wants something changed, the `traceway-write` skill covers the changes agents are allowed to make. Everything else is done in the dashboard, and the topic files say so.
<!-- mcp -->
- When the user wants something changed, the `traceway-write` skill covers the changes agents are allowed to make. Everything else is done in the dashboard, and the topic resources say so.
<!-- end -->
- When the user wants an application instrumented, use the `traceway-setup` skill.

## Core ideas

- **Organization** owns people, projects, dashboards, on-call and status pages. **Project** is one application, and almost every page is scoped to it. A trace can cross several projects of one organization.
- **Roles**: `owner`, `admin`, `user`, `readonly`, with per-project overrides for `user` and `readonly` members.
<!-- cli -->
- **Time windows**: every telemetry page is bounded by a range kept in the URL (`?preset=24h`, or `?from=&to=`). Presets: 5m, 30m, 60m, 3h, 6h, 12h, 24h, 3d, 7d, 1M, 3M. CLI and MCP reads take `--since` or `--from/--to`.
<!-- mcp -->
- **Time windows**: every telemetry page is bounded by a range kept in the URL (`?preset=24h`, or `?from=&to=`). Presets: 5m, 30m, 60m, 3h, 6h, 12h, 24h, 3d, 7d, 1M, 3M. Reads take `since`, or `from` and `to`.
<!-- end -->
- **Spans** describe work within a trace. Traceway recognizes endpoints, tasks and AI calls from spans. Exceptions and messages can also arrive in log records. A shared **trace ID** connects a request with downstream calls, logs and errors.
- **Alert, page, incident** are different things. An **alert** is a rule sending a notification. A **page** is an on-call escalation that keeps going until someone acknowledges it. An **incident** is a period when a monitor was down (or one recorded by hand), with an optional public story on a status page.

## Topics

| Topic | File | MCP resource | Covers |
|---|---|---|---|
| Issues | [issues.md](issues.md) | `traceway://knowledge/learn/issues` | Exceptions, fingerprinting, the issue and occurrence pages, archiving, regressions |
| Endpoints and tasks | [endpoints-and-tasks.md](endpoints-and-tasks.md) | `traceway://knowledge/learn/endpoints-and-tasks` | P50, P95, P99, impact score, Apdex, expected-performance marks, requests, background tasks |
| Spans, traces and logs | [traces-and-logs.md](traces-and-logs.md) | `traceway://knowledge/learn/traces-and-logs` | The span explorer, whole-trace waterfalls, distributed traces, log search, live tail |
| Browser RUM | [rum.md](rum.md) | `traceway://knowledge/learn/rum` | Web Vitals, client histograms, releases, affected users, SLOs, exemplars, sampling and SDK compatibility |
| Metrics and dashboards | [metrics-and-dashboards.md](metrics-and-dashboards.md) | `traceway://knowledge/learn/metrics-and-dashboards` | Metric names and tags, aggregations and rate, dashboards, widgets, templates, starring, share links and JWT-backed iframe embeds |
| Sessions, AI traces, profiles | [sessions-and-ai.md](sessions-and-ai.md) | `traceway://knowledge/learn/sessions-and-ai` | Session replay, LLM calls, conversations, flagged content, flame graphs |
| Monitors and status pages | [monitors.md](monitors.md) | `traceway://knowledge/learn/monitors` | HTTP, TCP and browser checks, runs, incidents, public status pages, post-mortems |
| Alerts | [alerts.md](alerts.md) | `traceway://knowledge/learn/alerts` | Every rule type and its settings, channels, cooldown, snooze, history |
| On-call | [on-call.md](on-call.md) | `traceway://knowledge/learn/on-call` | Teams, schedules, layers, overrides, escalation policies, pages, contact methods |
| Remote SDK config | [data-collection.md](data-collection.md) | `traceway://knowledge/learn/data-collection` | What browser and mobile apps send: stream, buffer and off per signal, rules, triggers, captures, preview (browser, Flutter, Android, iOS and React Native projects, 2.x SDKs) |
| Organization and access | [organization.md](organization.md) | `traceway://knowledge/learn/organization` | Projects, roles, the home page, organization views, Coding Agents, SDK Setup, Account, Settings, agent access |

## Page map

| Page | Path | Topic |
|---|---|---|
| Dashboard (home) | `/` | organization.md |
| Issues | `/issues`, `/issues/<hash>` | issues.md |
| Logs | `/logs` | traces-and-logs.md |
| Endpoints | `/endpoints`, `/endpoints/<endpoint>` | endpoints-and-tasks.md |
| Tasks | `/tasks` | endpoints-and-tasks.md |
| Traces | `/spans`, `/spans/<traceId>` | traces-and-logs.md |
| Profiles | `/profiles` | sessions-and-ai.md |
| Sessions | `/sessions` (browser and mobile projects) | sessions-and-ai.md |
| Visitor Paths | `/visitor-paths` (browser projects) | rum.md |
| AI Traces | `/ai-traces` (Traces), `/ai-traces/conversations`, `/ai-traces/users` | sessions-and-ai.md |
| Metrics (the project's dashboards) | `/dashboards` | metrics-and-dashboards.md |
| Shared dashboard | `/embed/dashboard` | metrics-and-dashboards.md |
| SLOs | `/slos` | rum.md |
| Monitors | `/monitors` (All monitors), `/monitors/status-pages`, `/monitors/post-mortems` | monitors.md |
| Public status page | `/status/<slug>` | monitors.md |
| Alerts | `/notifications` (Channels), `/notifications/rules`, `/notifications/history` | alerts.md |
| On-Call | `/on-call` (Pages), `/on-call/overview`, `/on-call/teams`, `/on-call/schedules`, `/on-call/policies` | on-call.md |
| Coding Agents | Panel at the top of the project or organization sidebar | organization.md |
| SDK Setup | `/connection` | organization.md |
| Account | `/account` (Personal Access Tokens), `/account/contact-methods`, `/account/notification-rules`, `/account/preferences` | organization.md, on-call.md |
| Project Settings | Dialog in the project sidebar or the pencil in the project picker (owners and admins) | organization.md |
| Organization Settings | `/settings` (owners and admins) | organization.md |
| Data Collection | `/data-collection` (browser and mobile projects) | data-collection.md |
| Organization | `/organization` (Overview), with `issues`, `traces`, `logs`, `dashboards`, `service-map`, `monitors` and `on-call` below it | organization.md |
| Project setup | `/setup` (an organization that already has projects: `/setup?mode=add`) | organization.md |

Browser, Flutter, Android, iOS and React Native projects have Sessions, Metrics, SLOs, Logs, Traces and Data Collection. Remote collection rules require the 2.x SDKs (`@tracewayapp/react-native` 2.1.0 or later for React Native). Older SDKs may still send data such as errors and session recordings.

## Common questions

| Question | Answer in |
|---|---|
| Why did two errors land in the same issue, or one error split in two? | issues.md, Fingerprinting |
| What does the impact score mean and why is this endpoint Critical? | endpoints-and-tasks.md |
| What happens when I acknowledge a page? Who gets paged next? | on-call.md, Pages and Escalation policies |
| Who is on call right now, and how do I swap a shift? | on-call.md, Schedules and Overrides |
| Snooze or disable a noisy alert? | alerts.md, Disable versus snooze |
| Why is my monitor down after one failure, or not down after several? | monitors.md, States and runs |
| How do I publish uptime to customers? | monitors.md, Status pages |
| Where do I write up the incident? | monitors.md, Post-mortems |
| Why is a span missing from the waterfall? | traces-and-logs.md |
| How do I share a dashboard or embed account-specific KPIs in my admin panel? | metrics-and-dashboards.md, Sharing and embedding a dashboard |
| Why does my counter metric only go up? | metrics-and-dashboards.md, Aggregations |
| Why did a browser send (or not send) console lines, requests or a replay? | data-collection.md |
| How do I capture everything one user's browser does for an hour? | data-collection.md, Captures |
| Where can I connect an agent or remove a login? | organization.md, Coding Agents |
| Can an agent change things in Traceway? | organization.md, How agents get access |
