# Build dashboards from an instrumented codebase

<!-- cli -->
Use this guide when asked to build or improve observability dashboards. Dashboard authoring is available through the `traceway-write` CLI and the write MCP server (`import_dashboards`). Read commands also work in `traceway`. A write credential, organization agent-write opt-in and write access are required. Do not change instrumentation or create projects merely to fill a chart unless that work was requested.
<!-- mcp -->
Use this guide when asked to build or improve observability dashboards. Dashboard authoring is available through the write MCP server (`import_dashboards`). The read tools also work on the read server. A write credential, organization agent-write opt-in and write access are required. Do not change instrumentation or create projects merely to fill a chart unless that work was requested.
<!-- end -->

## Find useful signals

Inspect the application's metric declarations AND recording sites: instrument name, unit, counter/gauge/histogram, cumulative versus delta semantics, attributes, recording frequency, and which success/failure paths record it. Inspect exporter/collector configuration for renaming, filtering and service names. A span or log named `checkout` does not imply a metric with that name exists.

Map the code's important operations to questions: Is work arriving? Is it completing? Are failures growing? Is a dependency slowing? Is capacity running out? For a worker, consider enqueue/completion throughput, retries, queue depth and processing duration. For an API, consider traffic, failures, duration and pool saturation. For business workflows, chart recorded outcomes, not guessed events. Select signals tied to an action someone can take; do not add every runtime metric by default.

Verify the deployment with the selected project and a representative time range:

```bash
traceway-write metrics discover --since 24h --output json
traceway-write metrics discover --name jobs.completed --key outcome --since 24h --output json
traceway-write metrics query --name jobs.completed --aggregation rate --group-by outcome --since 24h --output json
traceway-write dashboards list --output json
traceway-write dashboards library --output json
```

Discovery returns names, tag keys, stored types and units; tag-value discovery needs both `--name` and `--key`. Treat source code as intent and discovery/query results as evidence of what arrived. If empty, check the project, time range, deployment and recording path; do not present no data as zero or fabricate a metric. Report missing instrumentation separately. Record a compact mapping of each proposed chart to its source location, observed metric, aggregation, filters and operational question.

Prefer bounded dimensions such as outcome, queue, normalized route, dependency or `server_name`. Avoid request/user/order IDs and raw URLs. Grouped queries cap at 200 groups (`truncatedGroups`); narrow filters when truncated. Tags filter by exact equality. Multiple metric sources are independent series, not a formula language. For a ratio, a sum across metrics or anything else one metric cannot chart, use a PromQL source instead (see the JSON contract below); arbitrary SQL and joins are not supported.

## Pick the chart and aggregation

| `widgetType` | Use it for | Actual rendering behavior / limits |
|---|---|---|
| `line_chart` | Trends, spikes, latency averages, comparing instances or outcomes | One line per source/group; compare compatible units on the shared axis. Good default. |
| `area_chart` | Magnitude over time, such as backlog or memory | Filled time series; overlapping fills can obscure groups. |
| `stacked_area` | Contributions to an additive total, such as throughput by outcome | Stack mutually exclusive series with the same unit. Do not stack latency averages, percentiles, overlapping totals or unrelated gauges. |
| `bar_chart` | Comparing instances/queues at the end of the range | Horizontal bars use the latest bucket of each series, not totals over the range. |
| `single_value` | One headline measure, optionally with `showSparkline` | Only the first returned series is reduced. `avg` averages buckets, `sum`/`count` sum buckets, `min`/`max` take extrema; `last`/`rate` use the latest bucket. Avoid group-by or multiple sources here. |
| `gauge` | A bounded quantity with meaningful capacity/thresholds | Same first-series reduction as single value. Set `min`/`max` in the actual metric unit; never invent a capacity. |
| `table` | Latest/min/max/average summary of one series | Currently summarizes ONLY the first series across time; it is not a table of all groups or raw events. |
| `rating_bar` | Share of good, needs-improvement and poor experiences of a rated distribution (web vitals) | One source: the distribution with `aggregation: count` and `groupBy: rating`. Computed over the whole range; unrated observations are left out. |
| `breakdown_table` | Which pages, hosts or releases are slowest, weighted by how many hit them | One source grouped by a dimension (`url.path`, `host`, `service.version`), usually a percentile. Computed over the whole range; the dashboard adds a count per group, ranks the busiest first and shows `config.limit` rows (default 10). A `sum` or `count` source is a total per group. |

- **Cumulative counters:** `rate` computes per-second increases with reset handling. Use for requests, bytes or jobs only after verifying cumulative semantics. It needs previous samples; a newly started or sparse series may lack a rate. `sum` of cumulative snapshots is not an event total.
- **Gauges:** `avg` for typical level, `max` for worst saturation, `last` for the latest bucket value, `min` for remaining capacity floors. Understand whether aggregating across instances hides an overloaded instance; use group-by when it does.
- **Delta increments:** `sum` gives bucket totals; `count` counts stored points, not the events encoded in their values. Do not apply cumulative-counter `rate` blindly to delta values.
- **Histograms:** The server stores distributions and supports percentile/good-ratio widgets; explicit-bound backend histograms also retain `<name>.avg` and `<name>.count`. Discover actual names/types. Distribution sources take `p50`, `p75`, `p90`, `p95`, `p99` or `good_ratio` (with `threshold`), and import accepts them along with `rating_bar` and `breakdown_table`. A percentile in `single_value` or `gauge` is computed over the whole range; in a time series it is per bucket. Check values first with `traceway metrics query --aggregation p75 --whole-range`. Read [rum.md](rum.md) for browser charts, whole-range aggregation, units, sampling and exemplars.
- **Units:** preserve discovered units. A `unit` override changes display, not numeric scale. A fraction uses bounds 0..1; a percent uses 0..100. `complement: true` displays 1 minus the value (100 minus it when the returned unit is `%`), useful for CPU idle → busy. It is not an arbitrary conversion.

Start with workload health, then dependencies and capacity, then diagnostic breakdowns. Put the question and unit in clear titles, distinguish averages from latest/peak values, and use thresholds only when backed by an SLO, code limit or operator-provided capacity.

## JSON contract and example

Import a single document or `{ "schemaVersion": 1, "dashboards": [ ...documents ] }`. Each document has `schemaVersion: 1`, `name`, optional `description`, and `widgets` in display order. Use stable unique widget IDs of at most 20 letters/digits/underscores/hyphens; preserve existing IDs so home-page stars survive. Maximum 100 widgets per dashboard, 32 KiB per config.

Each widget has `id`, `title`, `widgetType`, and `config`. `config.sources` contains `{ "type": "metric", "name": "...", "aggregation": "..." }` with optional `tagFilters`, `groupBy`, `label`, `complement`, or `{ "type": "promql", "query": "..." }` with optional `label`, `complement`.

A `{"type":"logql","query":"sum(count_over_time({service_name=\"api\"} |= \"timeout\" [$__auto]))"}` source counts matching log lines. Use a numeric [LogQL query](https://docs.tracewayapp.com/learn/logql), with the same widget restrictions as PromQL. The dashboard interval sets `$__auto` for range queries. Check the result in the dashboard. For a direct query to the project Loki API, replace `$__auto` with the dashboard interval, such as `5m`.

A `{"type":"traceql","query":"{ resource.service.name = \"api\" && kind = server } | quantile_over_time(duration, .95) by (span.http.route)"}` source charts spans. Use a [TraceQL metrics query](https://docs.tracewayapp.com/learn/traceql), one that ends in `rate()`, `count_over_time()`, `quantile_over_time(...)` or another metrics function, with the same widget restrictions as PromQL. Each point uses spans that started in the preceding chart interval. For a total or percentile over the entire selected range, set `"instant": true` on the TraceQL source. Grafana import preserves this option for Tempo Instant queries. Durations are in seconds.

A PromQL source is evaluated by the Prometheus 3.16 engine over the project's metrics. Write a metric or label name as stored in quotes (`{"http.server.requests", "host.name"="web-1"}`) or with underscores (`http_server_requests{host_name="web-1"}`); no `_total` or unit suffix is added. Counters need `rate()`/`increase()`. Distributions are native histograms without `_bucket` series: `histogram_quantile(0.95, sum(rate(http_server_request_duration[$__rate_interval])))`. `$__interval`, `$__rate_interval` and `$__range` follow the dashboard; no other `$` variable exists. The result must be numbers; each series is labeled by its labels unless `label` is set. The dashboard's instance and share filters are added to every selector. PromQL sources do not work in `rating_bar` or `breakdown_table`. The server rejects a query that does not parse. Layout uses `colSpan` (1, 2 or 3) and `size` (`sm`, `md`, `lg`); visual options include `showLegend`, `yAxisLabel`, `unit`, `showSparkline`, `min`, `max`, `baseColor`, and `thresholds: [{ "value": 80, "color": "#f59e0b" }]`.

This example assumes discovery confirmed a cumulative `jobs.completed` counter with `outcome`, a `jobs.queue.depth` gauge with `queue`, and `jobs.duration.avg` in seconds. Replace these with verified names; it is not a universal template.

```json
{
  "schemaVersion": 1,
  "name": "Worker health",
  "description": "Completion throughput, backlog and mean processing duration",
  "widgets": [
    {
      "id": "jobs_throughput",
      "title": "Completed jobs per second by outcome",
      "widgetType": "stacked_area",
      "config": {
        "colSpan": 2,
        "showLegend": true,
        "sources": [{"type": "metric", "name": "jobs.completed", "aggregation": "rate", "groupBy": "outcome"}]
      }
    },
    {
      "id": "queue_depth",
      "title": "Queue depth by queue (peak per bucket)",
      "widgetType": "line_chart",
      "config": {
        "sources": [{"type": "metric", "name": "jobs.queue.depth", "aggregation": "max", "groupBy": "queue"}]
      }
    },
    {
      "id": "job_duration",
      "title": "Mean processing duration (seconds)",
      "widgetType": "line_chart",
      "config": {
        "sources": [{"type": "metric", "name": "jobs.duration.avg", "aggregation": "avg"}]
      }
    }
  ]
}
```

<!-- cli -->
## MCP equivalents
<!-- mcp -->
## Tool arguments
<!-- end -->

Use `discover_metrics` (optional `name` + `key` for tag values), `query_metrics`, `list_dashboards`, `dashboard_library`, and `export_dashboard`. These are read-only tools on both servers. `import_dashboards` exists only on the write server. Pass `project_id` when the server has no default project, plus `data` containing the document or bundle as a JSON object and optional `mode` (`create` or `upsert`). Example tool arguments:

```json
{"project_id":"<project-uuid>","mode":"create","data":{"schemaVersion":1,"name":"Worker health","widgets":[{"id":"queue_depth","title":"Queue depth","widgetType":"line_chart","config":{"sources":[{"type":"metric","name":"jobs.queue.depth","aggregation":"max"}]}}]}}
```

<!-- cli -->
Both CLI import and MCP import validate document shape, names, chart types, metric sources, supported aggregations and size limits before sending a write. `dashboards validate --file file.json` runs the same checks offline without login. Validation does not prove a metric exists or that permissions allow saving; query the sources and verify the saved export.
<!-- mcp -->
`import_dashboards` validates document shape, names, chart types, metric sources, supported aggregations and size limits before it writes. Validation does not prove a metric exists or that permissions allow saving; query the sources and verify the saved export.
<!-- end -->

## Save and verify

<!-- cli -->
```bash
traceway-write dashboards validate --file worker-health.json
traceway-write dashboards import --file worker-health.json --yes --output json
traceway-write dashboards export 42 --output json > worker-health.saved.json
```
<!-- mcp -->
```
import_dashboards {"data": <the worker-health document>}
export_dashboard {"id": 42}   # keep the saved export
```
<!-- end -->

Import defaults to `--mode create`: it creates copies, suffixing duplicate names with ` (imported)`, and applies them to the selected project. It is not idempotent; after an ambiguous timeout, list dashboards before retrying. The response includes created/updated counts and dashboard IDs. Use the returned ID rather than the illustrative `42`.

Use `dashboards library` to inspect organization-wide names and `appliedProjectIds` before upsert; `dashboards list` only shows the selected project's applied dashboards. For an existing dashboard, export it first, preserve unrelated widgets and their IDs, edit the document, then use:

```bash
traceway-write dashboards import --file worker-health.json --mode upsert --yes --output json
```

<!-- cli -->
Upsert matches names case-insensitively across the selected project's organization and replaces the ENTIRE matching definition and description. Dashboards are shared: all projects using that dashboard see the edit. It also applies the dashboard to the selected project. There is no optimistic-concurrency protection: re-export before saving if someone may have edited it, and reconcile changes. Keep the original export for restoration by upsert; creating a separately named copy is appropriate when the user requested a project-specific variant. Removing an assignment or deleting a dashboard still uses the UI. To hand someone a read-only link to a saved dashboard, or to embed it in the user's own application, read [dashboard-embedding.md](dashboard-embedding.md) (`traceway-write dashboards embed`, `create_dashboard_embed`).
<!-- mcp -->
Upsert matches names case-insensitively across the selected project's organization and replaces the ENTIRE matching definition and description. Dashboards are shared: all projects using that dashboard see the edit. It also applies the dashboard to the selected project. There is no optimistic-concurrency protection: re-export before saving if someone may have edited it, and reconcile changes. Keep the original export for restoration by upsert; creating a separately named copy is appropriate when the user requested a project-specific variant. Removing an assignment or deleting a dashboard still uses the UI. To hand someone a read-only link to a saved dashboard, or to embed it in the user's own application, read [dashboard-embedding.md](dashboard-embedding.md) (`create_dashboard_embed`).
<!-- end -->

<!-- cli -->
Pass `--yes` only for a user-requested change. State the dashboard name, selected project and shared edit scope before writing. Agent imports cannot override `organizationId` or `applyToProjectIds`; the CLI sends only the document and mode. A 403 is a policy decision, not a reason to try another route.
<!-- mcp -->
Import only on a user-requested change. State the dashboard name, selected project and shared edit scope before writing. Agent imports cannot override `organizationId` or `applyToProjectIds`; the tool sends only the document and mode. A 403 is a policy decision, not a reason to try another route.
<!-- end -->

<!-- cli -->
After saving, export and compare the saved sources/configuration, and query every source with its exact aggregation, filters and grouping; a PromQL source runs with `traceway metrics query --promql '<query>'` (`$__interval`, `$__rate_interval` and `$__range` are expanded there for the query's range, as on the dashboard). The CLI query does not apply visual `complement`; account for that when checking values. Check representative traffic and quiet periods, cardinality, units, and whether a chart is empty. Report created/updated IDs, questions the charts answer, any unverified signals, and how to restore the previous export. Successful JSON import alone does not prove that the charts have useful data.
<!-- mcp -->
After saving, export and compare the saved sources/configuration, and query every source with its exact aggregation, filters and grouping; a PromQL source runs as a `query_metrics` query with `promql` in place of `name` (`$__interval`, `$__rate_interval` and `$__range` are expanded there for the query's range, as on the dashboard). `query_metrics` does not apply visual `complement`; account for that when checking values. Check representative traffic and quiet periods, cardinality, units, and whether a chart is empty. Report created/updated IDs, questions the charts answer, any unverified signals, and how to restore the previous export. Successful JSON import alone does not prove that the charts have useful data.
<!-- end -->
