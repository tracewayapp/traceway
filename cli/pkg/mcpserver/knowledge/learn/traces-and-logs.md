# Spans, traces and logs

## Spans are the primitive

Traceway is OpenTelemetry native. A **trace** is one logical operation (a request, a queued job, an LLM call) as it moves through the system. It is a tree of **spans** that share one **trace id** (32 hex characters). Each span has a span id, a parent span id (empty for a root), a name, a kind (`SERVER`, `CLIENT`, `INTERNAL`, `PRODUCER`, `CONSUMER`), a start time, a duration, a status, attributes and events.

At ingest, some spans are also copied into the tables the list pages read. The copy keeps the span's ids:

| Span | Becomes |
|---|---|
| An HTTP `SERVER` span (or a root `INTERNAL` span with HTTP attributes) that is an entry point: no HTTP server span above it in the same export batch, so nested HTTP spans exported separately can each become an endpoint | An **endpoint** request (`endpoints-and-tasks.md`) |
| A `CONSUMER` span, or a root span with `console.command` | A **task** run |
| A span with `gen_ai.*` attributes, unless it already became an endpoint or task | An **AI trace** (`sessions-and-ai.md`) |
| An `exception` event (or `exception.*` attributes) on any span | An **issue** occurrence (`issues.md`) |
| Everything else | A span in the waterfall |

So an endpoint's waterfall is just the spans of its trace below its own span, and everything connected to it is whatever shares its trace id. An exception belongs to the nearest endpoint, task or AI trace above the span it happened on.

Two rules worth knowing when something seems missing:

- **Span reads are bound to 24 hours** either side of the entity being viewed. A span recorded further away is not shown on that page.
- **Orphans**: a span whose parent never arrived is shown under the trace's root entity, marked "Parent span is unavailable". It nests normally once the parent arrives.

## Traces page (`/spans`)

The span explorer: a search over every span of the project. Browser, Flutter, Android, iOS and React Native projects show their request and interaction spans here.

- **Filters**: span name (contains, case insensitive), service, kind, status (unset, ok, error), minimum and maximum duration, trace id, and up to 10 attribute filters, in the same filter bar as the logs page, with **is**, **is not**, **contains**, **doesn't contain**, **exists** and **doesn't exist**. The negated ones keep spans without the attribute.
- **Sort**: start time or duration, either direction.
- **Time range**: defaults to the last 60 minutes, and can be up to 31 days. A search that takes too long answers with a warning to narrow the range or add filters.
- The service filter lists the busiest 100 services in the range.
- **Chart**: above the results, open by default, the duration of every matching span. **Over time** draws P50, P95 and P99 per time slice (average, minimum, maximum, sum and count on request; drag to zoom). **Distribution** counts durations in bins and marks P50, P95 and P99; when the durations span a wide range (the slowest at least 20 times the fastest) the bins cover equal ratios, so the axis is logarithmic and fast and slow paths show as separate humps. The picker in the chart's corner charts a numeric attribute instead (`db.response.returned_rows`), and **Close** hides the chart. Each span is counted once even when a retried export stored it twice, so the chart's count equals the table's. Dashboard only.
- **Saved filters** work as on the logs page and keep this page's own search, filters and chart.
- From a trace: in any waterfall, the filter icon on a span attribute opens the span explorer filtered on it, and **Chart values** on a numeric attribute opens its chart for the same operation (service and span name).

### Spans stored more than once

OTLP does not promise that a span arrives exactly once. An exporter resends a batch when the answer is late, and the first attempt may already be stored; two Collector pipelines exporting the same data store a copy of every span. Traceway keeps every copy (same trace id and span id) and every read uses one of them:

- The copy kept is the one with the **longest duration**, with ties broken by content, so it is the same copy every time.
- **Filters apply to the kept copy.** A value only the other copy carries does not match, and a negated filter also follows the kept copy. This explains a span that a filter does not find although some stored copy has the value.
- Counts, pages and charts count the span once, so the chart's count equals the table's.

Cost, on ClickHouse: a search first finds the spans stored more than once and compares copies only for those, so a search or chart uses about 35 MB per million spans of the project in its range (a day of 4 million spans, about 140 MB), whatever the filters. Each query may use up to 1 GB, reached around 30 million spans in the range, and a query that reaches it answers with the same "narrow the range or add a filter" warning as a slow one. When every span is stored twice, a search uses about ten times as much memory and selective filters get slower: that pattern points at a doubled exporter or Collector pipeline, which is worth fixing at the source.

## The trace page (`/spans/<traceId>`)

The whole trace as one waterfall, across every service and **every project of the organization**, because the services of one trace usually report to different projects. Other organizations stay out.

- Each span has an icon and a color for its type (request, HTTP call, database, cache, queue, app code, and in AI traces agent, model, tool, embeddings, guardrail). Rows are tinted per service once a trace crosses services, error spans are red and hatched, and an HTTP span shows its status code.
- Clicking a span opens its details beside the waterfall (in a sheet on a narrow screen): timing, self time, service, kind, status, scope, parent and children, and attributes. Attributes load when the span is opened, and each one links to the span explorer (see above).
- The cog holds the view settings: **Tree** or **Flame** layout, **Self time**, **Time breakdown** and **Parent box**. **Apply** saves them to the user's account, so they follow the user to every waterfall and browser.
- Large traces: over 500 spans, any node with more than 50 children starts folded, with a pill counting the hidden spans and an error marker when one of them failed. **Expand all** and **Collapse all** sit in the header. Over the row cap, the page keeps errors first, then entry points, then the slowest spans, and says the trace is partial.
- The trace's logs are listed alongside, from every project of the organization, with a service column.
- The URL needs `?at=` (any time near the trace) and can carry `?span=` to highlight one span.

## Distributed trace card

On endpoint request pages, task run pages and issue events, a **Distributed Trace** card lists every endpoint, task, AI trace and exception that shares the trace id, across the projects the user can open, nested by span parentage. It only appears when there is more than one such node. Each node has a project badge and a **View** button. A browser request and the backend request it called share the trace id through W3C `traceparent` propagation, so they appear together. For the whole span tree, use **Open the whole trace** on the waterfall.

<!-- cli -->
Reading it from an agent: `traceway traces show <trace-id> --recorded-at <t>`, MCP `get_trace`. `--recorded-at` is the timestamp of the occurrence or node the trace id came from.
<!-- mcp -->
Reading it from an agent: `traceway traces show <trace-id> --recorded-at <t>`. `--recorded-at` is the timestamp of the occurrence or node the trace id came from.
<!-- end -->

## Logs (`/logs`)

OpenTelemetry log records with a timestamp, severity, service (`service.name`), body, trace id and span id, and three attribute layers:

- **Resource** attributes describe the process (`service.version`, `host.name`, `deployment.environment`).
- **Scope** attributes describe the logger or instrumentation library.
- **Log** attributes belong to one record (`user.id`, `order.id`).

Severity is a number, grouped into levels: TRACE 1 to 4, DEBUG 5 to 8, INFO 9 to 12, WARN 13 to 16, ERROR 17 to 20, FATAL 21 and up. The **Level** filter is a threshold: **Level is at least WARN** keeps warnings and worse.

Filters, which all combine:

- **The filter bar**: typed text searches the message (the body). Picking or typing a field instead, such as `service is payments` or `service!=payments`, adds a filter. Each filter is a pill whose field, comparison and value can be clicked to change. On ClickHouse a single-word body search is a fast whole-word match that is case sensitive (`timeout` does not find `Timeout` or `timeouts`). Anything longer, and every search on SQLite and DuckDB, is a case-insensitive substring match.
- **Level**: a threshold from TRACE to FATAL.
- **Service**, **Scope**, **Trace ID**, **Span ID** and **Exact message**, with **is** and **is not**. Service and Scope also take **contains** and **doesn't contain**.
- **Attribute filters**: any `resource.*`, `scope.*` or log attribute key (typed as `log.<key>`), with the same four comparisons, or **exists** / **doesn't exist**, which match on the key alone. **is not** is how teams mute a noisy logger. In an expanded log row, the filter icon on an attribute offers the same operators for that value and key, and the body, trace id, span id and scope tiles filter on an exact match in one click. A log attribute whose own key starts with `resource.` or `scope.` is shown as `log.<key>`.
- **Time range**: presets or custom, 24 hours by default. Results are newest first by default (timestamp, level and service are sortable), and scrolling to the end of the list loads more.

Filters are kept in the URL, so a filtered view can be shared.

**Charting attribute values**: on an attribute whose value is a number, the tile menu offers **Chart values**. The chart covers the logs the current filters select. **Over time** draws, per time slice, the average, P50, P95, P99, minimum, maximum, sum and count (average and maximum by default; hover for one slice, drag to zoom). **Distribution** counts the values in round bins and marks P50, P95 and P99. Only JSON-style numbers (`12`, `-3.5`, `1e3`) are charted; the chart says how many values were not numbers. Dashboard only.

**Saved filters** (next to the search bar) store the search, its filters and an open chart under a name, optionally with the time range. A **Personal** filter (the default) is visible only to the person who saved it, read-only members included. A **Shared** one is visible to everyone in the project, and changing it needs write access. Names are unique within each list, ignoring case, at most 100 per list and page. Dashboard only.

**Live** turns the page into a live tail. It polls every 5 seconds, prepends new records and keeps up to 2000 rows. It works with preset ranges only, honours every filter, holds the scroll position while reading, and changing the sort stops it.

Structured message templates (Serilog, `Microsoft.Extensions.Logging` and others) are rendered inline: `{Provider}` in the body is replaced by the matching attribute and highlighted. A placeholder with no attribute stays as written.

**Logs and traces**: a log written inside an active span carries that span's trace and span ids. Every endpoint request, task run and AI trace page has a **Logs** panel with that trace's logs from the same project, and the trace page lists them from the whole organization.

Retention: 90 days on ClickHouse. Self-hosted SQLite and DuckDB keep 30 days by default, and an operator can also cap the row count.

## Reading it from an agent

| Task | CLI | MCP tool |
|---|---|---|
| Search logs | `traceway logs query --since 1h [--min-severity 17] [--service S] [--search text] [--trace-id T]` | `query_logs` |
| Logs of one request | `traceway logs query --trace-id <trace-id> --since 24h` | `query_logs` with `trace_id` |
| A whole distributed trace | `traceway traces show <trace-id> --recorded-at <t>` | `get_trace` |

The span explorer and the waterfall's span details are dashboard only. For one request's spans, open the endpoint or task request (`get_endpoint_request`, `get_task`), which returns its span waterfall.

A trace id is usually the fastest route to a root cause: one id gives the request, its downstream calls, its logs and its exceptions.
