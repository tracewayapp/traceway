# How Traceway Interprets OpenTelemetry Data

Use this reference to choose span kinds, name routes and verify where backend telemetry appears in Traceway.

## Sending Data

| What | Value |
|---|---|
| Traces | `POST https://<instance>/api/otel/v1/traces` |
| Metrics | `POST https://<instance>/api/otel/v1/metrics` |
| Logs | `POST https://<instance>/api/otel/v1/logs` |
| Profiles | `POST https://<instance>/api/otel/v1development/profiles` (OTLP profiles, the development signal) |
| Auth | `Authorization: Bearer <project-token>` header on every request |
| Encoding | OTLP/HTTP: both `application/x-protobuf` and `application/json` are accepted. OTLP/gRPC is NOT supported. |
| Compression | Optional `Content-Encoding: gzip`. The backend limit is 10 MiB both before and after decompression. Larger requests return `413`. |

Anything whose `Content-Type` is not `application/x-protobuf` or `application/protobuf` is parsed as OTLP/JSON, so a missing `Content-Type` header still works for JSON exporters. When ingest is saturated the endpoints answer `503` with a `Retry-After` header. That is a back-pressure signal to retry, not a misconfiguration.

## What the Dashboard Shows

Open **Traces** to search for any stored span or follow a request across services. A span can also contribute to other views.

| Page | What to look for |
|---|---|
| **Endpoints** | HTTP requests grouped by route, with latency percentiles, error rates and Apdex |
| **Tasks** | Background jobs, consumers and commands grouped by span name |
| **Issues** | Errors grouped by stack trace |
| **AI Traces** | Model calls with token counts, costs and conversations |

## Span Classification Rules (exact)

Traceway keeps the original trace ID, span ID and parent span ID on each accepted span. Send backend telemetry to an OpenTelemetry project. Browser and mobile projects store spans and exceptions without creating endpoints, tasks or AI traces. The same restriction applies to spans with `traceway.collection.source=diagnostic` and resources with `traceway.sdk.name=@tracewayapp/frontend`.

For other spans, the first match wins.

1. An **`INTERNAL` span with exception attributes** creates an Issue and stays a plain span. This applies when `exception.type`, `exception.message` or `exception.stacktrace` has a nonempty string value on the span.
2. An **HTTP entry point** creates an Endpoint. It needs one of `http.request.method`, `http.method`, `http.route` or `url.path`. A root `INTERNAL` span qualifies, as does a `SERVER` span unless a local HTTP `SERVER` ancestor already represents the same request.
3. A **`CONSUMER` span** creates a Task, even when it has a parent. A root `INTERNAL` span with a nonempty `console.command` also creates a Task.
4. A **model call** creates an AI Trace. Set `openinference.span.kind` to `LLM` or, if that kind is absent or empty, include a `gen_ai.*` attribute.
5. **Other spans** appear in **Traces**. A child span also appears in its parent's waterfall. A plain `INTERNAL` root span named `my-job` is searchable by name but has no task statistics.

Traceway checks HTTP ancestors inside the same `ResourceSpans` block. It stops at a remote or missing parent or a `CLIENT` or `PRODUCER` parent. Sending a request and its nested server span in separate batches can therefore count the request twice.

Record an exception with `span.recordException(error)` to keep a model call or command eligible for its own page. Each `exception` event creates an Issue occurrence without affecting the rules above. If there are no exception events, Traceway looks for the exception attributes from rule 1 on any span kind.

## Endpoints: Name and Route Parameters

This is where most integrations go wrong. The endpoint name displayed and grouped in the dashboard is built as:

```
<method> <route>
```

e.g. `GET /api/users/:id`. The pieces come from span attributes, with these exact rules:

- **Method**: `http.request.method` (current semconv), falling back to `http.method` (old semconv).
- **Route**: `http.route`, falling back to `url.path`. A `http.route` value that does not start with `/` is ignored entirely (treated as absent).
- If the method is present but no route can be resolved, the span name is used as the route. If the method is missing, the route is discarded too and the raw span name alone becomes the endpoint name, even when `http.route` is set correctly. A method attribute is required for the route to be used at all.

### The cardinality quirk: `http.route` is mandatory

`http.route` must contain the **route pattern with parameter placeholders**, never the concrete URL:

```
correct: http.route = /api/users/:id        -> one endpoint: "GET /api/users/:id"
correct: http.route = /api/users/{id}       -> one endpoint: "GET /api/users/{id}"
wrong:   http.route missing, url.path only  -> thousands of endpoints: "GET /api/users/1", "GET /api/users/2", ...
```

The placeholder style (`:id`, `{id}`, `<id>`) does not matter. Traceway uses the route string as-is. What matters is that the string is **identical for every request hitting that route**. If `http.route` is missing, Traceway falls back to `url.path`, which contains real IDs, and the Endpoints page explodes into one row per unique URL. Express and Hono (via `@hono/otel`) set `http.route` to the path template automatically, but verify it in the dashboard after setup; it's the #1 thing to check.

A route that does not start with `/` is discarded outright, as if the attribute were absent. Two real instrumentations trip over this rule:

Symfony caveat: the stock `open-telemetry/opentelemetry-auto-symfony` package sets `http.route` to the Symfony route *name* (e.g. `app_user_show`), not a path template. Traceway ignores it and falls back to `url.path`, so endpoint grouping for raw Symfony auto-instrumentation degrades to literal paths. Use the Traceway Symfony integration (see the Symfony guide) instead.

Django caveat: `opentelemetry-instrumentation-django` copies `http.route` straight from Django's URL pattern, which never has a leading slash (e.g. `api/users/<int:user_id>/`). Traceway discards it, and the default Django instrumentation emits no `url.path` either (it is still on the old HTTP conventions, which use `http.target` and `http.url`). With no method-and-route pair to build from, the endpoint name falls back to the span name, which already starts with the method. Rows then arrive as `GET GET api/users/<int:user_id>/`, one per concrete URL, and never group. See the Django guide for the fix.

### Other endpoint attributes Traceway reads

| Attribute (current semconv) | Legacy fallback also read | Used for |
|---|---|---|
| `http.response.status_code` | `http.status_code` | Status, error rate, 4xx/5xx breakdown |
| `http.response.body.size` | `http.response_content_length` | Response size |
| `client.address` | `net.peer.ip` | Client IP |

Note that `url.path` is the **only** route fallback Traceway reads. An instrumentation still on the old HTTP semantic conventions emits `http.target` and `http.url` instead of `url.path`, so it has no usable fallback at all: if its `http.route` is missing or unusable, there is nothing left to build a route from.

Quirks:

- **404s collapse to `UNMATCHED` only when no real route matched.** A span with a proper `http.route` (starts with `/`, and is not a catch-all made only of slashes and wildcards like `/`, `/*`, `/**`) keeps its own endpoint name even on a 404, because a deliberate "not found" response on a real route is worth seeing under that route. The rewrite to a single `UNMATCHED` row happens when `http.route` is missing or unusable (only `url.path` available), or when the framework reported a catch-all route, which is what Express middleware, Spring resource handlers and not-found handlers emit for unmatched requests. That is what keeps bot scans and typo'd URLs out of the endpoint list.
- **Missing status code becomes `0`, and so does a wrongly typed one.** Traceway reads `http.response.status_code` only when it is an OTLP **integer** value. A status sent as a double or as a string is ignored and the endpoint is stored with status `0`, even though the attribute still shows "200" on the row. The same strictness applies everywhere: `http.route`, `http.request.method` and `db.statement` are read only as strings, and `traceway.is_stream` only as a real boolean (the string `"true"` does nothing). Standard OTel SDKs get the types right; hand-rolled OTLP/JSON exporters are where this goes wrong. Without a usable status code, error tracking and Apdex for that endpoint are meaningless.
- **Array- and map-valued attributes are dropped from the stored attribute map.** Only string, int, double and bool attribute values are kept (non-strings are stringified). An attribute whose value is an array or a nested key/value list never appears on the endpoint, task, span or exception row. Flatten it into scalar attributes if you need it in the dashboard.
- **Streaming endpoints** (long-lived responses that would otherwise look like terrible P99s) are detected when: status is `101` (WebSocket upgrade), the vendor attribute `traceway.is_stream` is a real boolean `true`, or the captured response header attribute (exactly the lowercase key `http.response.header.content-type`) has a value that *starts with* `text/event-stream`. So `text/event-stream; charset=utf-8` matches, but a combined `application/json, text/event-stream` does not. OTel clients don't capture response headers by default, and some instrumentations normalize the key differently (`Content-Type`, `content_type`), which Traceway will not read. For SSE endpoints, setting `traceway.is_stream` manually is the reliable path. Streaming endpoints keep their request count and error rate, but latency percentiles and Apdex are zeroed (connection lifetime is not request latency).
- **Successful health checks are dropped at ingestion, and the rule is broader than `/health`.** Projects are created with this on (`drop_healthy_healthchecks`, toggleable in project settings). An endpoint span is discarded, together with its child spans, when all of these hold: the method is `GET` or `HEAD`, the status code is below 400, and the path matches one of the built-in names (`/health`, `/healthz`, `/healthcheck`, `/health-check`, `/health_check`, `/ping`, `/livez`, `/readyz`, `/live`, `/ready`, `/alive`, `/up`, `/heartbeat`, `/status`, `/ht`, `/actuator/health`), starts with `/actuator/health/`, **ends with `/health`**, or matches a custom pattern configured on the project (`*` allowed at either end). Trailing slashes and case are ignored. Two consequences worth checking: a real application route named `/status` or `/up` will never appear on the Endpoints page, and a health check that fails (4xx/5xx) or that recorded an exception is always kept, which is what keeps outages visible.
- **Apdex thresholds are hardcoded, and they differ by page.** The Endpoints list buckets requests as satisfied up to 750 ms, tolerating up to 1.5 s, bad above that or on any 5xx. Both boundaries shift upward by the endpoint's slow-endpoint offset when one is configured (Endpoints page -> slow endpoint threshold). The endpoint detail page computes its displayed Apdex score with 500 ms / 2 s boundaries instead (no offset), and the apdex-drop notification rule uses flat 750 ms / 1.5 s. None of the thresholds are configurable.

## Tasks: Scheduled Jobs, Cron, Queue Consumers

Background work appears on the **Tasks** page only when the span has `SpanKind.CONSUMER`:

```typescript
import { trace, SpanKind, SpanStatusCode } from "@opentelemetry/api";

const tracer = trace.getTracer("my-app");

async function runScheduledJob() {
  await tracer.startActiveSpan(
    "cleanup-expired-sessions",          // becomes the Task name, must be stable
    { kind: SpanKind.CONSUMER },
    async (span) => {
      try {
        await doWork();
        span.setStatus({ code: SpanStatusCode.OK });
      } catch (error) {
        span.recordException(error);     // becomes an Issue, linked to this Task
        span.setStatus({ code: SpanStatusCode.ERROR, message: error.message });
        throw error;
      } finally {
        span.end();
      }
    }
  );
}
```

Quirks:

- **The span name IS the task name, and Traceway groups tasks by name.** Use a stable identifier like `cleanup-expired-sessions` or `process-email-queue`. Never put job IDs, timestamps, or user IDs in the span name. Each unique name becomes a separate task group.
- **Every `CONSUMER` span becomes a Task, even non-root ones.** If a queue library's auto-instrumentation already emits `CONSUMER` spans (e.g. Kafka/RabbitMQ consumers, Symfony Messenger), do NOT wrap them in another `CONSUMER` span. You'd get duplicate Task entries.
- If a job appears only in **Traces**, check the span kind. The default `SpanKind.INTERNAL` needs `console.command` on a root command span to create a Task. Use `SpanKind.CONSUMER` for jobs.
- **Tasks and endpoints are timestamped when they start in V2.** A job starting at 01:00 and finishing at 03:00 appears at 01:00. Widen the time range when a long-running job seems missing.
- Per-job context (job ID, batch size) belongs in span **attributes**, where it shows on the task detail page without affecting grouping.

## Database Queries and Child Spans

Work inside an endpoint or task (DB queries, cache hits, outgoing HTTP calls, custom business logic) should be **child spans** of the entity's root span. They render in the waterfall on the Endpoint/Task detail page.

How Traceway handles them:

- **The span name is replaced by the SQL text when present**: if the span has `db.query.text` (current semconv) or `db.statement` (old semconv), that value is displayed instead of the span name. So a `pg.query` span carrying `db.statement = "SELECT * FROM users WHERE id = $1"` shows the query itself in the waterfall. This is what makes auto-instrumented DB clients (`pg`, `mysql2`, `mongodb`, `ioredis`, Prisma via `@prisma/instrumentation`) useful out of the box.
- **A waterfall is the spans below the entry point.** An Endpoint, Task or AI Trace page shows every span of its trace that sits below its own span, in the same project. This means DB spans must be created **inside the active context** of the request/task span (`startActiveSpan`, or the framework middleware's context). A DB span created outside any active context becomes a root `INTERNAL` span of a trace of its own, and no page shows it except the span explorer.
- **A promoted span stays in its trace.** A span that becomes an Endpoint, Task or AI Trace is still an ordinary span of its trace. So a `CONSUMER` span created inside an HTTP request gets its own Task page, and it also appears, with its children, in the waterfall of the Endpoint that started it when both report to the same project. Across projects each page shows its own project's spans, and the Distributed Trace card links the pages.
- A span whose parent never arrives (a collector dropped it, say) is shown on the page of the trace's root entry point, marked "Parent span is unavailable". It takes its proper place as soon as the parent is stored.
- For databases without auto-instrumentation (e.g. SQLite), create a manual child span and set `db.system` + `db.statement` attributes so it renders like the auto-instrumented ones.

## Issues: Exceptions

Errors become **Issues** when recorded as a span **event named `exception`** (`span.recordException(error)` does exactly this) with the standard attributes:

- `exception.type`: error class, e.g. `TypeError`
- `exception.message`: error message
- `exception.stacktrace`: full stack trace text

Setting the same `exception.*` keys as plain span **attributes** (instead of an event) also works. Traceway builds an Issue from the attributes when no `exception` event is present on the span.

Every span event named `exception` produces its own Issue occurrence, so a span that records three exceptions writes three occurrences. The attribute path is used only when the span has no `exception` event at all.

The stack-trace text that gets hashed is picked in this order:

1. Honeycomb-style structured frames, when `exception.structured_stacktrace.urls` is present (with `.functions` / `.lines` / `.columns`). Used by some browser and edge SDKs.
2. `exception.stacktrace`.
3. Android/JVM structured frames, when `exception.structured_stacktrace.classes` is present (with `.methods` / `.source_files` / `.lines`).

An `exception.type: exception.message` header is prepended unless the stack trace already starts with the type, which JVM agents do.

Quirks:

- **Follow the trace ID to find the failing span.** An exception on a plain root span has no related endpoint or task. Traceway can link a child span's exception to its enclosing request or job even if they arrive in separate exports.
- **`exception.stacktrace` is stripped from every stored attribute map.** The readable attribute maps omit the blob; the Issue keeps the symbolicated stack trace, while the preserved OTLP payload also retains the original source stack trace. Don't re-add it under another key. For JS and Android telemetry the exception's attribute map additionally carries `telemetry.sdk.language`, copied down from the Resource.
- **Let Traceway group exceptions.** Send the original stack. Before hashing, Traceway normalizes runtime values such as addresses, UUIDs, emails and long numbers. It strips machine-specific paths and version suffixes. JavaScript frames keep a column on line 1 to distinguish positions in minified bundles. Java, Kotlin and Scala frames lose their line numbers.
- **Upload source maps before deploying JavaScript.** Traceway resolves frames before grouping when `telemetry.sdk.language` is `nodejs`, `webjs`, `javascript` or `typescript`, or when the scope is `next.js` or an npm-scoped name such as `@scope/package`. Without an upload token, the project keeps unresolved frames.
- **Check for an existing upload token first.** Traceway creates one for new browser, Flutter, Android and iOS projects. For a JavaScript backend, select **Connection > Manual > Node.js > Source Map Upload** in its OpenTelemetry project. For React Native, open **Source Map Upload** under **Manual**. Choose **Generate Upload Token** only if the project has none. Regenerating a token replaces the old one.
- **Match the release's files.** Use debug IDs or unique bundle filenames such as `app.41de.js`. Traceway can resolve `app.min.js` with `app.min.js.map`. Upload `.map`, `.js`, `.cjs` and `.mjs` files to `POST /api/sourcemaps/upload` in the multipart `files` field, up to 50 MiB per file.

## Metrics

OTLP metrics sent to `/api/otel/v1/metrics` are stored under their **original names**. There is no renaming or namespacing. For backend projects, each supported incoming metric is auto-registered (name, unit, type) in the metric registry, becomes discoverable in the dashboard's metric explorer, and can be charted in custom widgets or queried via `traceway metrics query --name <name>`.

Conversion rules per OTLP metric type:

| OTLP type | Stored as | Registered type |
|---|---|---|
| Gauge | `<name>`, value as-is | `gauge` |
| Sum (monotonic) | `<name>`, value as-is | `counter` |
| Sum (non-monotonic) | `<name>`, value as-is | `gauge` |
| Histogram | Mergeable distribution; also `<name>.count` and `<name>.avg` when count and sum allow | Distribution plus legacy count/average series |
| ExponentialHistogram | Mergeable distribution | Distribution |
| Summary | Dropped | - |

Quirks:

- **Histogram buckets are retained.** Current servers compute p50/p75/p90/p95/p99 and good ratios from merged distributions. Point metrics cannot supply percentiles. Merge full-window buckets before calculating a headline percentile, never average per-bucket percentiles. Use `--whole-range` in the CLI or `whole_range: true` in MCP for a window percentile. See [rum.md](rum.md).
- **Temporality matters.** Use delta for application metrics. Backend cumulative histograms are differenced using per-instance memory; behind a multi-instance load balancer, prefer delta or exporter affinity to avoid overlapping counts. Cumulative counter points need `rate`; delta counters need `sum` for totals. The legacy histogram `.avg`/`.count` series are not a substitute for distribution percentiles.
- **Client projects have a separate path.** Browser SDK 2.x (stable 2.0.0 and later) sends bounded catalog/custom delta histograms and sums, with route/release/environment/device dimensions. Arbitrary gauges and cumulative series are dropped. Event-derived metrics from a `2.0.0-beta.N` prerelease cover only uploaded events, and SDK 1.x sends no performance metrics. The Flutter, Android and iOS 2.x SDKs aggregate `app.*` metrics (app start, screen display times, slow and frozen frames, hangs, crashes, sessions, users, peak memory, requests; Android and iOS also `app.anr` and `app.oom`) on the device the same way, as does `@tracewayapp/react-native` 2.1.0 or later for sessions, users, fatal JavaScript errors and requests. See [rum.md](rum.md) for limits and verification.
- **Tags come from data-point attributes plus a small resource allowlist.** Resource attributes are not copied onto metric points, with these exceptions. `service.name` becomes the `server_name` tag (and overwrites a data-point attribute of that name). The fixed allowlist retains host/platform metadata (`host.name`, `host.id`, `host.arch`, `os.type`, `os.description`, cloud provider/region/availability zone) and grouping identity for processes, containers, Kubernetes (`k8s.cluster.name`, pod, namespace, node, deployment, container), and PostgreSQL databases. Every other resource attribute (`deployment.environment`, for example) is dropped. A data-point attribute wins over the resource value when both use the same key. Any other per-series dimension must be a data-point attribute, and keep its cardinality low.
- **Raw metric points expire after 7 days** (ClickHouse TTL). Queries over wider ranges read pre-aggregated rollups instead (1-minute rollups are kept 30 days, 1-hour rollups 1 year, 1-day rollups indefinitely), so older metrics lose granularity rather than disappearing.

### Built-in metric names

The dashboard's built-in system charts (Dashboards page templates, default widget suggestions) read these **exact hardcoded names**:

| Name | Meaning | Unit |
|---|---|---|
| `cpu.used_pcnt` | CPU usage | percent (0–100) |
| `mem.used` | Memory used | MB |
| `mem.total` | Memory total | MB |
| `go.go_routines` | Goroutine count | count |
| `go.heap_objects` | Heap objects | count |
| `go.num_gc` | Total GC cycles | count |
| `go.gc_pause` | Last GC pause | nanoseconds |

An OTel project's metrics (e.g. hostmetrics' `system.cpu.utilization`) do NOT populate those built-in charts. They appear as custom metrics under their own names, chartable via custom widgets. To fill the built-in CPU/memory charts from an OTel pipeline, the metrics must be emitted under the exact names and units above.

## Logs

OTLP logs sent to `/api/otel/v1/logs` appear on the **Logs** page. From each LogRecord, Traceway reads: timestamp (falling back to `observedTimeUnixNano` when `timeUnixNano` is unset), severity number and text, body, trace ID and span ID (stored as hex), and three separate attribute maps (resource, scope, and log-record attributes), each independently filterable.

What the Logs page (and `traceway logs query`) can filter by: minimum severity, service name (from the `service.name` resource attribute), trace ID, span ID, instrumentation scope name, free-text body search, and attribute key/value filters scoped to resource, scope, or log attributes.

Quirks:

- **Emit logs inside the active span context.** The trace ID on a log record is what links it to the Endpoint/Task that produced it. OTel log bridges do this automatically when a span is active.
- **Severity text is derived and uppercased.** `severityText` is stored upper-cased. When the record carries none, Traceway derives it from the severity number: `0` gives an empty string, `1-4` TRACE, `5-8` DEBUG, `9-12` INFO, `13-16` WARN, `17-20` ERROR, `21` and above FATAL. Those buckets do not match the OTel names one for one (WARN2 through WARN4 all become WARN), so filter by severity *number* when you need precision.
- **Non-string bodies are coerced to text.** Numbers, booleans and bytes are stringified; arrays and key/value maps are JSON-encoded into the body string. A structured log body is therefore searchable as its JSON text.
- **Body search over ranges longer than 24 hours requires at least one additional filter** (service, severity, trace, or attribute). Unbounded full-text scans are rejected.
- A JS `exception.stacktrace` attribute on a log record is source-map symbolicated, same as span exceptions.
- Logs are retained for 90 days on ClickHouse deployments (table TTL). On self-hosted SQLite/DuckDB deployments a retention worker prunes them, defaulting to 30 days and configurable. Spans, endpoints, tasks, and exceptions have no fixed expiry on ClickHouse deployments; metrics roll up with their own TTLs (see Metrics above).

## Resource Attributes

Set these once on the OTel `Resource`. They tag everything the service exports:

| Resource attribute | Shown in Traceway as | Notes |
|---|---|---|
| `service.name` | Server Name | Set via `OTEL_SERVICE_NAME` or SDK config. Distinguishes instances/services within a project. |
| `service.version` | App Version | Enables release-over-release comparison. On Cloudflare Workers, derived from `cloudflare.script_version.id` automatically. |
| `telemetry.sdk.language` | - | Drives JS symbolication; set automatically by every OTel SDK. |

## Vendor Extension Attributes

Traceway recognizes these non-standard span attributes:

| Attribute | Type | Purpose |
|---|---|---|
| `traceway.is_stream` | boolean | Mark an endpoint span as streaming (SSE/long-poll) so its duration is excluded from latency percentiles. |

## Verification Checklist

After wiring up any project, confirm in the dashboard (or via `traceway` CLI):

1. **Endpoints page**: routes are grouped by pattern (`GET /api/users/:id`), NOT one row per concrete URL. If you see raw IDs, `http.route` is not being set.
2. **Endpoints page**: status codes are non-zero.
3. **Tasks page**: each scheduled job appears under one stable name after triggering it. (Dashboard only for the grouped list. The CLI has `traceway tasks show <taskId> --recorded-at <ts>` for a single run, but no task list command.)
4. **Issues page**: a deliberately thrown error shows up with a readable stack trace.
5. **Endpoint detail -> Spans card**: DB queries appear as children showing the SQL text.

With the `traceway` CLI (`--since` takes relative ranges like `1h`, `24h`, `7d`):

```bash
traceway endpoints list --since 1h
traceway exceptions list --since 1h
traceway logs query --since 1h --min-severity 17
traceway metrics query --name <metric-name> --since 1h
```

Canonical span storage is subject to permission and healthcheck filtering and rejected-row handling. Graphs are limited by authorized projects, a lookup time window, row count and UTF-8 attribute byte budgets; arrival order does not remove those limits.

Browser/server correlation uses standard W3C trace context and the same `traceId`. Span links retain their target trace and span IDs without merging traces.
