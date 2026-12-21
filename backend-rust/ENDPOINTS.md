# Endpoint audit

355 of 355 entries checked. The inventory includes 309 API handlers of the Go source at `dfb7d4a21`, 21 API preflights, 24 origin routes and the fallback. See [middleware](MIDDLEWARE.md) for the global and per-route checks.

A check means both servers passed a common test with the same expected status. API handlers also need an entry in the Rust router, the Go app-auth classification and matching successful runtime dispatch traces. The links show the Go handler name, the principal Rust module and up to three shared test drivers. A test may exercise a route while setting up another operation. The checks cover those scenarios only. They do not prove every branch, response field, transaction or query equivalent.

Run `./audit.sh` to regenerate this file. The SQLite probes collect table names from synchronous statements in successful requests, grouped by method, route and matched status. Both, Go only and Rust only describe observed sets. Common identity and permission lookups are suppressed when showing domain data. SQL text, parameter values, user data and tokens are never written to the report. SQL tracing cannot see work on independent background threads, cache hits, all statements inside triggers, or every cascade. For example, Go flushes promoted spans in workers. The [trace tests](tests/traces.py) check their persisted results separately.

The six entries without shared SQL cover provider configuration, two email previews and three file upload paths. [Replay](tests/symbols.py), [storage queue](tests/upload_queue.py) and [symbolication](tests/dwarf.py) tests check downstream effects outside the synchronous SQL trace.

The following differences in direct SQL were reviewed.

- Dashboard deletion uses foreign-key cascades for assignments and stars in Rust. See SQLite migrations 0026 and 0028.
- Check deletion resolves pages by project, rule type and deduplication key directly. The Go rule lookup also joins channels. [Runner tests](tests/runner.py) verify that active pages close.
- Post-mortem creation checks incident project ownership directly and joins status pages for manual incidents. Go also looks up the synthetic check. See [document tests](tests/documents.py) and [runner tests](tests/runner.py).
- Additional Rust reads and inline writes appear under Rust only. They can affect latency. The [storage suites](tests/pgch.sh) and [DuckDB tests](tests/duckdb.sh) exercise selected paths on the other stores.

Static asset tests include the missing-file fallback for `/assets/*filepath`. There are no files in that subtree of the reference bundle. The fallback test includes the API-only 404. See [the validation limits](README.md#what-the-tests-cover) before using this as release evidence.

## Go API and preflights

- [x] `OPTIONS /api/report` · `CORSReport` → [src/routes.rs](src/routes.rs) · 204 [origin.py](tests/origin.py)
- [x] `POST /api/report` · `clientcontrollers.ClientController.Report` → [src/native.rs](src/native.rs) · 200 [native.py](tests/native.py) [alerts.py](tests/alerts.py) [channels.py](tests/channels.py)
  <br>Guards · `CORSReport` → `UseClientAuth` → `PrefetchReportBody` → `IngestAdmission` → `UseGzip`
  <br>SQL · Both endpoints_v2, exceptions_v2, metric_points, sessions, spans_v2, tasks_v2 · Rust only archived_exceptions, escalation_policies, fired_notifications, notification_channels, notification_outbox, notification_rules, pages
- [x] `OPTIONS /api/recordings` · `CORSReport` → [src/routes.rs](src/routes.rs) · 204 [origin.py](tests/origin.py)
- [x] `POST /api/recordings` · `clientcontrollers.RecordingsController.Ingest` → [src/native.rs](src/native.rs) · 200 [symbols.py](tests/symbols.py) [details.py](tests/details.py) [native.py](tests/native.py)
  <br>Guards · `CORSReport` → `UseClientAuth` → `PrefetchReportBody` → `IngestAdmission` → `UseGzip`
  <br>SQL · No shared domain SQL observed
- [x] `OPTIONS /api/profiles/ingest` · `CORSReport` → [src/routes.rs](src/routes.rs) · 204 [origin.py](tests/origin.py)
- [x] `POST /api/profiles/ingest` · `clientcontrollers.ProfileIngestController.Ingest` → [src/profiles/mod.rs](src/profiles/mod.rs) · 200 [objects.py](tests/objects.py) [profiles.py](tests/profiles.py)
  <br>Guards · `CORSReport` → `UseClientAuth` → `PrefetchReportBody` → `IngestAdmission` → `UseGzip`
  <br>SQL · Both profiles, profiling_samples, profiling_stacks
- [x] `OPTIONS /api/otel/v1/traces` · `CORSReport` → [src/routes.rs](src/routes.rs) · 204 [origin.py](tests/origin.py)
- [x] `OPTIONS /api/otel/v1/metrics` · `CORSReport` → [src/routes.rs](src/routes.rs) · 204 [origin.py](tests/origin.py)
- [x] `OPTIONS /api/otel/v1/logs` · `CORSReport` → [src/routes.rs](src/routes.rs) · 204 [origin.py](tests/origin.py)
- [x] `OPTIONS /api/otel/v1development/profiles` · `CORSReport` → [src/routes.rs](src/routes.rs) · 204 [origin.py](tests/origin.py)
- [x] `POST /api/otel/v1/traces` · `otelcontrollers.OtelController.ExportTraces` → [src/ingest.rs](src/ingest.rs) · 200 [traces.py](tests/traces.py) [ai.py](tests/ai.py) [alerts.py](tests/alerts.py)
  <br>Guards · `CORSReport` → `UseClientAuth` → `otelcontrollers.PrefetchBody` → `IngestAdmission`
  <br>SQL · Rust only ai_traces_v2, archived_exceptions, endpoints_v2, escalation_policies, exceptions_v2, fired_notifications, notification_channels, notification_outbox, notification_rules, pages, spans_v2, tasks_v2
- [x] `POST /api/otel/v1/metrics` · `otelcontrollers.OtelController.ExportMetrics` → [src/ingest.rs](src/ingest.rs) · 200 [contract.py](tests/contract.py) [checks_query_apis.py](tests/checks_query_apis.py) [cli_tables.py](tests/cli_tables.py)
  <br>Guards · `CORSReport` → `UseClientAuth` → `otelcontrollers.PrefetchMetricsBody` → `MetricsAdmission`
  <br>SQL · Both metric_points · Rust only metric_histograms, metric_registry
- [x] `POST /api/otel/v1/logs` · `otelcontrollers.OtelController.ExportLogs` → [src/ingest.rs](src/ingest.rs) · 200 [contract.py](tests/contract.py) [archive.py](tests/archive.py) [charts.py](tests/charts.py)
  <br>Guards · `CORSReport` → `UseClientAuth` → `otelcontrollers.PrefetchBody` → `IngestAdmission`
  <br>SQL · Both exceptions_v2, log_records, session_recording_reasons, sessions · Rust only ai_traces_v2, archived_exceptions, endpoints_v2, notification_channels, notification_outbox, notification_rules, tasks_v2
- [x] `POST /api/otel/v1development/profiles` · `otelcontrollers.OtelController.ExportProfiles` → [src/profiles/mod.rs](src/profiles/mod.rs) · 200 [checks_sdk_setup.py](tests/checks_sdk_setup.py) [objects.py](tests/objects.py) [profiles.py](tests/profiles.py)
  <br>Guards · `CORSReport` → `UseClientAuth` → `otelcontrollers.PrefetchBody` → `IngestAdmission`
  <br>SQL · Both profiles, profiling_samples, profiling_stacks
- [x] `OPTIONS /api/otel/v1/opamp` · `OpampCors` → [src/routes.rs](src/routes.rs) · 204 [origin.py](tests/origin.py)
- [x] `POST /api/otel/v1/opamp` · `opampcontrollers.OpampController.Poll` → [src/sdk/wire.rs](src/sdk/wire.rs) · 200 [checks_sdk_setup.py](tests/checks_sdk_setup.py) [parity_ingest.py](tests/parity_ingest.py) [sdk.py](tests/sdk.py)
  <br>Guards · `OpampCors` → `UseClientAuth` → `OpampAdmission`
  <br>SQL · Both sdk_captures, sdk_config_rules
- [x] `GET /api/projects` · `ProjectController.ListProjects` → [src/account.rs](src/account.rs) · 200 [contract.py](tests/contract.py) [accounts.py](tests/accounts.py) [checks_sdk_setup.py](tests/checks_sdk_setup.py)
  <br>Guards · `UseAppAuth`
  <br>SQL · Both organization_users, personal_access_tokens, project_user_roles, projects, users
- [x] `POST /api/projects` · `ProjectController.CreateProject` → [src/account.rs](src/account.rs) · 201 [checks_alerting.py](tests/checks_alerting.py) [checks_monitors.py](tests/checks_monitors.py) [checks_oncall.py](tests/checks_oncall.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both dashboard_templates, dashboards, project_dashboards
- [x] `POST /api/projects/batch` · `ProjectController.BatchCreateProjects` → [src/setup.rs](src/setup.rs) · 201 [checks_sdk_setup.py](tests/checks_sdk_setup.py) [setup_flow.py](tests/setup_flow.py)
  <br>Guards · `UseAppAuth` → `Transactional`
  <br>SQL · Both dashboard_templates, dashboards, project_dashboards
- [x] `PUT /api/projects` · `ProjectController.UpdateProject` → [src/account.rs](src/account.rs) · 200 [accounts.py](tests/accounts.py) [ai.py](tests/ai.py) [alerts.py](tests/alerts.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `RequireWriteAccess`
  <br>SQL · Both organization_users, project_user_roles, projects
- [x] `DELETE /api/projects` · `ProjectController.DeleteProject` → [src/account.rs](src/account.rs) · 200 [cancellation.py](tests/cancellation.py) [accounts.py](tests/accounts.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `RequireWriteAccess`
  <br>SQL · Both metric_registry, notification_channels, notification_outbox, notification_rules, pages, project_dashboards, sdk_captures, sdk_config_rules, source_maps, starred_dashboard_widgets, widget_groups
- [x] `GET /api/health/deep` · `HealthDeepController.Get` → [src/overview.rs](src/overview.rs) · 200 [gates.py](tests/gates.py) [checks_sdk_setup.py](tests/checks_sdk_setup.py) [overview.py](tests/overview.py)
  <br>Guards · `UseHealthDeepToken`
  <br>SQL · Both check_runs, notification_outbox, slos, synthetic_checks, synthetic_runners
- [x] `GET /api/email-preview` · `EmailPreviewController.Index` → [src/monitor/mail.rs](src/monitor/mail.rs) · 200 [import_preview.py](tests/import_preview.py)
  <br>SQL · No shared domain SQL observed
- [x] `GET /api/email-preview/:template` · `EmailPreviewController.Show` → [src/monitor/mail.rs](src/monitor/mail.rs) · 200 [import_preview.py](tests/import_preview.py) [parity_notify.py](tests/parity_notify.py)
  <br>SQL · No shared domain SQL observed
- [x] `POST /api/stats` · `MetricRecordController.FindHomepageStats` → [src/overview.rs](src/overview.rs) · 200 [overview.py](tests/overview.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both endpoints_v2, exceptions_v2, metric_points
- [x] `GET /api/dashboard` · `DashboardController.GetDashboard` → [src/overview.rs](src/overview.rs) · 200 [overview.py](tests/overview.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both endpoints_v2, exceptions_v2, metric_points
- [x] `GET /api/dashboard/overview` · `DashboardController.GetDashboardOverview` → [src/overview.rs](src/overview.rs) · 200 [overview.py](tests/overview.py) [parity_follow.py](tests/parity_follow.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both archived_exceptions, endpoints_v2, exceptions_v2, slow_endpoints
- [x] `GET /api/metrics/application` · `MetricsController.GetApplicationMetrics` → [src/overview.rs](src/overview.rs) · 200 [overview.py](tests/overview.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both metric_points · Rust only endpoints_v2, exceptions_v2
- [x] `GET /api/metrics/stats` · `MetricsController.GetStatsMetrics` → [src/overview.rs](src/overview.rs) · 200 [overview.py](tests/overview.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both endpoints_v2, exceptions_v2 · Rust only metric_points
- [x] `GET /api/metrics/server` · `MetricsController.GetServerMetrics` → [src/overview.rs](src/overview.rs) · 200 [overview.py](tests/overview.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both metric_points · Rust only endpoints_v2, exceptions_v2
- [x] `POST /api/metrics/query` · `MetricQueryController.Query` → [src/metrics.rs](src/metrics.rs) · 200 [queries.py](tests/queries.py) [client_metrics.py](tests/client_metrics.py) [distributions.py](tests/distributions.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both log_records, metric_histograms, metric_points, metric_registry, spans_v2
- [x] `POST /api/metrics/exemplars` · `MetricQueryController.Exemplars` → [src/metrics.rs](src/metrics.rs) · 200 [checks_dashboards.py](tests/checks_dashboards.py) [client_metrics.py](tests/client_metrics.py) [distributions.py](tests/distributions.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both metric_exemplars
- [x] `GET /api/metrics/discover` · `MetricQueryController.Discover` → [src/metrics.rs](src/metrics.rs) · 200 [checks_dashboards.py](tests/checks_dashboards.py) [client_metrics.py](tests/client_metrics.py) [distributions.py](tests/distributions.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both metric_histograms, metric_points, metric_registry
- [x] `GET /api/metrics/discover/instances` · `MetricQueryController.DiscoverInstances` → [src/metrics.rs](src/metrics.rs) · 200 [checks_dashboards.py](tests/checks_dashboards.py) [contract.py](tests/contract.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both metric_points · Rust only metric_histograms, metric_registry
- [x] `GET /api/metrics/discover/tags` · `MetricQueryController.DiscoverTags` → [src/metrics.rs](src/metrics.rs) · 200 [checks_dashboards.py](tests/checks_dashboards.py) [parity_ingest.py](tests/parity_ingest.py) [contract.py](tests/contract.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both metric_histograms, metric_points · Rust only metric_registry
- [x] `GET /api/metrics/discover/org` · `MetricQueryController.DiscoverOrg` → [src/metrics.rs](src/metrics.rs) · 200 [distributions.py](tests/distributions.py)
  <br>Guards · `UseAppAuth`
  <br>SQL · Both metric_histograms, metric_points · Rust only metric_registry
- [x] `PUT /api/metrics/registry` · `MetricQueryController.UpdateRegistry` → [src/metrics.rs](src/metrics.rs) · 200 [distributions.py](tests/distributions.py) [prom_metadata.py](tests/prom_metadata.py) [rollups.py](tests/rollups.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `RequireWriteAccess`
  <br>SQL · Both metric_registry
- [x] `GET /api/prometheus/:projectId/api/v1/query` · `PrometheusAPIController.Query` → [src/query/mod.rs](src/query/mod.rs) · 200 [checks_query_apis.py](tests/checks_query_apis.py) [expressions.py](tests/expressions.py) [parity_promql.py](tests/parity_promql.py)
  <br>Guards · `PrometheusErrors` → `BasicAuthToken` → `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both metric_histograms, metric_points, metric_registry
- [x] `POST /api/prometheus/:projectId/api/v1/query` · `PrometheusAPIController.Query` → [src/query/mod.rs](src/query/mod.rs) · 200 [checks_query_apis.py](tests/checks_query_apis.py) [queries.py](tests/queries.py)
  <br>Guards · `PrometheusErrors` → `BasicAuthToken` → `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both metric_histograms, metric_points, metric_registry
- [x] `GET /api/prometheus/:projectId/api/v1/query_range` · `PrometheusAPIController.QueryRange` → [src/query/mod.rs](src/query/mod.rs) · 200 [checks_query_apis.py](tests/checks_query_apis.py) [expressions.py](tests/expressions.py) [parity_promql.py](tests/parity_promql.py)
  <br>Guards · `PrometheusErrors` → `BasicAuthToken` → `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both metric_histograms, metric_points, metric_registry
- [x] `POST /api/prometheus/:projectId/api/v1/query_range` · `PrometheusAPIController.QueryRange` → [src/query/mod.rs](src/query/mod.rs) · 200 [checks_query_apis.py](tests/checks_query_apis.py) [queries.py](tests/queries.py)
  <br>Guards · `PrometheusErrors` → `BasicAuthToken` → `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both metric_histograms, metric_points, metric_registry
- [x] `GET /api/prometheus/:projectId/api/v1/series` · `PrometheusAPIController.Series` → [src/query/mod.rs](src/query/mod.rs) · 200 [checks_query_apis.py](tests/checks_query_apis.py) [parity_promql.py](tests/parity_promql.py) [prom_metadata.py](tests/prom_metadata.py)
  <br>Guards · `PrometheusErrors` → `BasicAuthToken` → `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both metric_histograms, metric_points
- [x] `POST /api/prometheus/:projectId/api/v1/series` · `PrometheusAPIController.Series` → [src/query/mod.rs](src/query/mod.rs) · 200 [prom_metadata.py](tests/prom_metadata.py) [queries.py](tests/queries.py)
  <br>Guards · `PrometheusErrors` → `BasicAuthToken` → `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both metric_histograms, metric_points
- [x] `GET /api/prometheus/:projectId/api/v1/labels` · `PrometheusAPIController.Labels` → [src/query/mod.rs](src/query/mod.rs) · 200 [checks_query_apis.py](tests/checks_query_apis.py) [parity_promql.py](tests/parity_promql.py) [queries.py](tests/queries.py)
  <br>Guards · `PrometheusErrors` → `BasicAuthToken` → `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both metric_histograms, metric_points
- [x] `POST /api/prometheus/:projectId/api/v1/labels` · `PrometheusAPIController.Labels` → [src/query/mod.rs](src/query/mod.rs) · 200 [queries.py](tests/queries.py)
  <br>Guards · `PrometheusErrors` → `BasicAuthToken` → `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both metric_histograms, metric_points
- [x] `GET /api/prometheus/:projectId/api/v1/query_exemplars` · `PrometheusAPIController.QueryExemplars` → [src/query/mod.rs](src/query/mod.rs) · 200 [queries.py](tests/queries.py)
  <br>Guards · `PrometheusErrors` → `BasicAuthToken` → `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both organization_users, projects
- [x] `POST /api/prometheus/:projectId/api/v1/query_exemplars` · `PrometheusAPIController.QueryExemplars` → [src/query/mod.rs](src/query/mod.rs) · 200 [queries.py](tests/queries.py)
  <br>Guards · `PrometheusErrors` → `BasicAuthToken` → `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both organization_users, projects
- [x] `GET /api/prometheus/:projectId/api/v1/format_query` · `PrometheusAPIController.FormatQuery` → [src/query/mod.rs](src/query/mod.rs) · 200 [queries.py](tests/queries.py)
  <br>Guards · `PrometheusErrors` → `BasicAuthToken` → `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both organization_users, projects
- [x] `POST /api/prometheus/:projectId/api/v1/format_query` · `PrometheusAPIController.FormatQuery` → [src/query/mod.rs](src/query/mod.rs) · 200 [queries.py](tests/queries.py)
  <br>Guards · `PrometheusErrors` → `BasicAuthToken` → `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both organization_users, projects
- [x] `GET /api/prometheus/:projectId/api/v1/label/:name/values` · `PrometheusAPIController.LabelValues` → [src/query/mod.rs](src/query/mod.rs) · 200 [checks_query_apis.py](tests/checks_query_apis.py) [parity_promql.py](tests/parity_promql.py) [prom_metadata.py](tests/prom_metadata.py)
  <br>Guards · `PrometheusErrors` → `BasicAuthToken` → `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both metric_histograms, metric_points
- [x] `GET /api/prometheus/:projectId/api/v1/metadata` · `PrometheusAPIController.Metadata` → [src/query/mod.rs](src/query/mod.rs) · 200 [checks_query_apis.py](tests/checks_query_apis.py) [parity_promql.py](tests/parity_promql.py) [prom_metadata.py](tests/prom_metadata.py)
  <br>Guards · `PrometheusErrors` → `BasicAuthToken` → `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both metric_registry
- [x] `GET /api/prometheus/:projectId/api/v1/status/buildinfo` · `PrometheusAPIController.BuildInfo` → [src/query/mod.rs](src/query/mod.rs) · 200 [queries.py](tests/queries.py)
  <br>Guards · `PrometheusErrors` → `BasicAuthToken` → `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both organization_users, projects
- [x] `GET /api/loki/:projectId/loki/api/v1/query` · `LokiAPIController.Query` → [src/query/loki.rs](src/query/loki.rs) · 200 [log_templates.py](tests/log_templates.py) [pipelines.py](tests/pipelines.py) [queries.py](tests/queries.py)
  <br>Guards · `LokiErrors` → `BasicAuthToken` → `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both log_records
- [x] `POST /api/loki/:projectId/loki/api/v1/query` · `LokiAPIController.Query` → [src/query/loki.rs](src/query/loki.rs) · 200 [queries.py](tests/queries.py)
  <br>Guards · `LokiErrors` → `BasicAuthToken` → `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both log_records
- [x] `GET /api/loki/:projectId/loki/api/v1/query_range` · `LokiAPIController.QueryRange` → [src/query/loki.rs](src/query/loki.rs) · 200 [log_templates.py](tests/log_templates.py) [pipelines.py](tests/pipelines.py) [queries.py](tests/queries.py)
  <br>Guards · `LokiErrors` → `BasicAuthToken` → `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both log_records
- [x] `POST /api/loki/:projectId/loki/api/v1/query_range` · `LokiAPIController.QueryRange` → [src/query/loki.rs](src/query/loki.rs) · 200 [queries.py](tests/queries.py)
  <br>Guards · `LokiErrors` → `BasicAuthToken` → `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both log_records
- [x] `GET /api/loki/:projectId/loki/api/v1/series` · `LokiAPIController.Series` → [src/query/loki.rs](src/query/loki.rs) · 200 [checks_query_apis.py](tests/checks_query_apis.py) [queries.py](tests/queries.py)
  <br>Guards · `LokiErrors` → `BasicAuthToken` → `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both log_records
- [x] `POST /api/loki/:projectId/loki/api/v1/series` · `LokiAPIController.Series` → [src/query/loki.rs](src/query/loki.rs) · 200 [checks_query_apis.py](tests/checks_query_apis.py) [queries.py](tests/queries.py)
  <br>Guards · `LokiErrors` → `BasicAuthToken` → `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both log_records
- [x] `GET /api/loki/:projectId/loki/api/v1/labels` · `LokiAPIController.Labels` → [src/query/loki.rs](src/query/loki.rs) · 200 [checks_query_apis.py](tests/checks_query_apis.py) [queries.py](tests/queries.py)
  <br>Guards · `LokiErrors` → `BasicAuthToken` → `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both log_records
- [x] `POST /api/loki/:projectId/loki/api/v1/labels` · `LokiAPIController.Labels` → [src/query/loki.rs](src/query/loki.rs) · 200 [checks_query_apis.py](tests/checks_query_apis.py) [queries.py](tests/queries.py)
  <br>Guards · `LokiErrors` → `BasicAuthToken` → `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both log_records
- [x] `GET /api/loki/:projectId/loki/api/v1/index/stats` · `LokiAPIController.IndexStats` → [src/query/loki.rs](src/query/loki.rs) · 200 [checks_query_apis.py](tests/checks_query_apis.py) [loki_fields.py](tests/loki_fields.py)
  <br>Guards · `LokiErrors` → `BasicAuthToken` → `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both log_records
- [x] `POST /api/loki/:projectId/loki/api/v1/index/stats` · `LokiAPIController.IndexStats` → [src/query/loki.rs](src/query/loki.rs) · 200 [checks_query_apis.py](tests/checks_query_apis.py) [loki_fields.py](tests/loki_fields.py)
  <br>Guards · `LokiErrors` → `BasicAuthToken` → `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both log_records
- [x] `GET /api/loki/:projectId/loki/api/v1/label` · `LokiAPIController.Labels` → [src/query/loki.rs](src/query/loki.rs) · 200 [checks_query_apis.py](tests/checks_query_apis.py) [queries.py](tests/queries.py)
  <br>Guards · `LokiErrors` → `BasicAuthToken` → `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both log_records
- [x] `GET /api/loki/:projectId/loki/api/v1/label/:name/values` · `LokiAPIController.LabelValues` → [src/query/loki.rs](src/query/loki.rs) · 200 [checks_query_apis.py](tests/checks_query_apis.py) [queries.py](tests/queries.py)
  <br>Guards · `LokiErrors` → `BasicAuthToken` → `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both log_records
- [x] `GET /api/loki/:projectId/loki/api/v1/detected_fields` · `LokiAPIController.DetectedFields` → [src/query/loki.rs](src/query/loki.rs) · 200 [checks_query_apis.py](tests/checks_query_apis.py) [loki_fields.py](tests/loki_fields.py)
  <br>Guards · `LokiErrors` → `BasicAuthToken` → `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both log_records
- [x] `GET /api/loki/:projectId/loki/api/v1/detected_labels` · `LokiAPIController.DetectedLabels` → [src/query/loki.rs](src/query/loki.rs) · 200 [loki_fields.py](tests/loki_fields.py)
  <br>Guards · `LokiErrors` → `BasicAuthToken` → `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both organization_users, projects
- [x] `GET /api/loki/:projectId/loki/api/v1/patterns` · `LokiAPIController.Patterns` → [src/query/loki.rs](src/query/loki.rs) · 200 [loki_fields.py](tests/loki_fields.py)
  <br>Guards · `LokiErrors` → `BasicAuthToken` → `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both organization_users, projects
- [x] `GET /api/loki/:projectId/loki/api/v1/index/volume` · `LokiAPIController.Volume` → [src/query/loki.rs](src/query/loki.rs) · 200 [loki_fields.py](tests/loki_fields.py)
  <br>Guards · `LokiErrors` → `BasicAuthToken` → `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both organization_users, projects
- [x] `GET /api/loki/:projectId/loki/api/v1/index/volume_range` · `LokiAPIController.VolumeRange` → [src/query/loki.rs](src/query/loki.rs) · 200 [loki_fields.py](tests/loki_fields.py)
  <br>Guards · `LokiErrors` → `BasicAuthToken` → `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both organization_users, projects
- [x] `GET /api/loki/:projectId/loki/api/v1/status/buildinfo` · `LokiAPIController.BuildInfo` → [src/query/loki.rs](src/query/loki.rs) · 200 [queries.py](tests/queries.py)
  <br>Guards · `LokiErrors` → `BasicAuthToken` → `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both organization_users, projects
- [x] `GET /api/dashboards` · `DashboardsController.List` → [src/dashboards/mod.rs](src/dashboards/mod.rs) · 200 [checks_dashboards.py](tests/checks_dashboards.py) [documents.py](tests/documents.py) [mcp_reads.py](tests/mcp_reads.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `Transactional`
  <br>SQL · Both dashboards, project_dashboards
- [x] `POST /api/dashboards` · `DashboardsController.Create` → [src/dashboards/mod.rs](src/dashboards/mod.rs) · 201 [checks_dashboards.py](tests/checks_dashboards.py) [documents.py](tests/documents.py) [parity_dash.py](tests/parity_dash.py)
  <br>Guards · `UseAppAuth` → `Transactional`
  <br>SQL · Both dashboards, project_dashboards
- [x] `GET /api/dashboards/library` · `DashboardsController.Library` → [src/dashboards/mod.rs](src/dashboards/mod.rs) · 200 [documents.py](tests/documents.py)
  <br>Guards · `UseAppAuth` → `Transactional`
  <br>SQL · Both dashboards, project_dashboards
- [x] `POST /api/dashboards/populate-defaults` · `DashboardsController.PopulateDefaults` → [src/dashboards/mod.rs](src/dashboards/mod.rs) · 201 [checks_dashboards.py](tests/checks_dashboards.py) [documents.py](tests/documents.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `RequireWriteAccess` → `Transactional`
  <br>SQL · Both dashboard_templates, dashboards, project_dashboards
- [x] `GET /api/dashboards/starred` · `DashboardsController.ListStarred` → [src/dashboards/mod.rs](src/dashboards/mod.rs) · 200 [checks_dashboards.py](tests/checks_dashboards.py) [documents.py](tests/documents.py) [parity_ops_backfill.py](tests/parity_ops_backfill.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `Transactional`
  <br>SQL · Both dashboards, project_dashboards, starred_dashboard_widgets
- [x] `PUT /api/dashboards/reorder` · `DashboardsController.Reorder` → [src/dashboards/mod.rs](src/dashboards/mod.rs) · 200 [documents.py](tests/documents.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `RequireWriteAccess` → `Transactional`
  <br>SQL · Both project_dashboards
- [x] `POST /api/dashboards/:id/embed-token` · `DashboardsController.CreateEmbedToken` → [src/dashboards/embed.rs](src/dashboards/embed.rs) · 201 [checks_dashboards.py](tests/checks_dashboards.py) [documents.py](tests/documents.py) [parity_dash.py](tests/parity_dash.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `RequireWriteAccess` → `Transactional`
  <br>SQL · Both dashboards, project_dashboards
- [x] `GET /api/embedded-dashboards/:uuid` · `DashboardsController.GetEmbed` → [src/dashboards/embed.rs](src/dashboards/embed.rs) · 200 [documents.py](tests/documents.py) [parity_dash.py](tests/parity_dash.py)
  <br>Guards · `RateLimitPerIP(embedOpensPerMinute, time.Minute)`
  <br>SQL · Both dashboards, project_dashboards
- [x] `GET /api/embedded-dashboards/:uuid/widgets/:wid` · `DashboardsController.GetEmbedWidget` → [src/dashboards/embed.rs](src/dashboards/embed.rs) · 200 [checks_dashboards.py](tests/checks_dashboards.py) [documents.py](tests/documents.py) [parity_dash.py](tests/parity_dash.py)
  <br>Guards · `RateLimitPerIP(embedWidgetReadsPerMinute, time.Minute)`
  <br>SQL · Both dashboards, log_records, metric_points, metric_registry, project_dashboards, spans_v2
- [x] `GET /api/dashboards/:id` · `DashboardsController.Get` → [src/dashboards/mod.rs](src/dashboards/mod.rs) · 200 [checks_dashboards.py](tests/checks_dashboards.py) [documents.py](tests/documents.py) [import_preview.py](tests/import_preview.py)
  <br>Guards · `UseAppAuth` → `Transactional`
  <br>SQL · Both dashboards, project_dashboards, starred_dashboard_widgets
- [x] `PUT /api/dashboards/:id` · `DashboardsController.Update` → [src/dashboards/mod.rs](src/dashboards/mod.rs) · 200 [documents.py](tests/documents.py)
  <br>Guards · `UseAppAuth` → `Transactional`
  <br>SQL · Both dashboards
- [x] `DELETE /api/dashboards/:id` · `DashboardsController.Delete` → [src/dashboards/mod.rs](src/dashboards/mod.rs) · 200 [checks_dashboards.py](tests/checks_dashboards.py) [documents.py](tests/documents.py) [parity_dash.py](tests/parity_dash.py)
  <br>Guards · `UseAppAuth` → `Transactional`
  <br>SQL · Both dashboards · Go only project_dashboards, starred_dashboard_widgets
- [x] `GET /api/dashboards/export` · `DashboardsController.ExportOrganization` → [src/dashboards/mod.rs](src/dashboards/mod.rs) · 200 [documents.py](tests/documents.py)
  <br>Guards · `UseAppAuth` → `Transactional`
  <br>SQL · Both dashboards
- [x] `POST /api/dashboards/import` · `DashboardsController.Import` → [src/dashboards/mod.rs](src/dashboards/mod.rs) · 201 [checks_dashboards.py](tests/checks_dashboards.py) [documents.py](tests/documents.py) [traceql.py](tests/traceql.py)
  <br>Guards · `UseAppAuth` → `Transactional`
  <br>SQL · Both dashboards, project_dashboards
- [x] `POST /api/dashboards/import/grafana` · `DashboardsController.ImportGrafana` → [src/dashboards/mod.rs](src/dashboards/mod.rs) · 201 [import_preview.py](tests/import_preview.py) [parity_dash.py](tests/parity_dash.py) [traceql.py](tests/traceql.py)
  <br>Guards · `UseAppAuth` → `Transactional`
  <br>SQL · Both dashboards, project_dashboards
- [x] `GET /api/dashboards/:id/export` · `DashboardsController.Export` → [src/dashboards/mod.rs](src/dashboards/mod.rs) · 200 [checks_dashboards.py](tests/checks_dashboards.py) [documents.py](tests/documents.py) [mcp_writes.py](tests/mcp_writes.py)
  <br>Guards · `UseAppAuth` → `Transactional`
  <br>SQL · Both dashboards
- [x] `PUT /api/dashboards/:id/apply` · `DashboardsController.Apply` → [src/dashboards/mod.rs](src/dashboards/mod.rs) · 200 [documents.py](tests/documents.py) [parity_dash.py](tests/parity_dash.py)
  <br>Guards · `UseAppAuth` → `Transactional`
  <br>SQL · Both dashboards, project_dashboards
- [x] `DELETE /api/dashboards/:id/apply/:projectId` · `DashboardsController.Unapply` → [src/dashboards/mod.rs](src/dashboards/mod.rs) · 200 [checks_dashboards.py](tests/checks_dashboards.py) [documents.py](tests/documents.py) [parity_dash.py](tests/parity_dash.py)
  <br>Guards · `UseAppAuth` → `Transactional`
  <br>SQL · Both dashboards, project_dashboards, starred_dashboard_widgets
- [x] `POST /api/dashboards/:id/copy` · `DashboardsController.Copy` → [src/dashboards/mod.rs](src/dashboards/mod.rs) · 201 [documents.py](tests/documents.py) [parity_dash.py](tests/parity_dash.py)
  <br>Guards · `UseAppAuth` → `Transactional`
  <br>SQL · Both dashboards, project_dashboards
- [x] `POST /api/dashboards/:id/widgets` · `DashboardsController.AddWidget` → [src/dashboards/widgets.rs](src/dashboards/widgets.rs) · 201 [checks_dashboards.py](tests/checks_dashboards.py) [documents.py](tests/documents.py)
  <br>Guards · `UseAppAuth` → `Transactional`
  <br>SQL · Both dashboards
- [x] `PUT /api/dashboards/:id/widgets/reorder` · `DashboardsController.ReorderWidgets` → [src/dashboards/widgets.rs](src/dashboards/widgets.rs) · 200 [documents.py](tests/documents.py)
  <br>Guards · `UseAppAuth` → `Transactional`
  <br>SQL · Both dashboards
- [x] `PUT /api/dashboards/:id/widgets/:wid` · `DashboardsController.UpdateWidget` → [src/dashboards/widgets.rs](src/dashboards/widgets.rs) · 200 [documents.py](tests/documents.py) [parity_dash.py](tests/parity_dash.py)
  <br>Guards · `UseAppAuth` → `Transactional`
  <br>SQL · Both dashboards
- [x] `DELETE /api/dashboards/:id/widgets/:wid` · `DashboardsController.DeleteWidget` → [src/dashboards/widgets.rs](src/dashboards/widgets.rs) · 200 [checks_dashboards.py](tests/checks_dashboards.py) [documents.py](tests/documents.py)
  <br>Guards · `UseAppAuth` → `Transactional`
  <br>SQL · Both dashboards, starred_dashboard_widgets
- [x] `PUT /api/dashboards/:id/widgets/:wid/star` · `DashboardsController.ToggleStar` → [src/dashboards/widgets.rs](src/dashboards/widgets.rs) · 200 [checks_dashboards.py](tests/checks_dashboards.py) [documents.py](tests/documents.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `RequireWriteAccess` → `Transactional`
  <br>SQL · Both dashboards, project_dashboards, starred_dashboard_widgets
- [x] `PUT /api/starred-widgets/reorder` · `DashboardsController.ReorderStarred` → [src/dashboards/widgets.rs](src/dashboards/widgets.rs) · 200 [documents.py](tests/documents.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `RequireWriteAccess` → `Transactional`
  <br>SQL · Both project_dashboards, starred_dashboard_widgets
- [x] `PUT /api/starred-widgets/:id` · `DashboardsController.UpdateStarredLayout` → [src/dashboards/widgets.rs](src/dashboards/widgets.rs) · 200 [checks_dashboards.py](tests/checks_dashboards.py) [documents.py](tests/documents.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `RequireWriteAccess` → `Transactional`
  <br>SQL · Both starred_dashboard_widgets
- [x] `GET /api/dashboard-templates` · `DashboardTemplateController.List` → [src/dashboards/mod.rs](src/dashboards/mod.rs) · 200 [documents.py](tests/documents.py)
  <br>Guards · `UseAppAuth` → `Transactional`
  <br>SQL · Both dashboard_templates
- [x] `POST /api/dashboard-templates/:key/install` · `DashboardTemplateController.Install` → [src/dashboards/mod.rs](src/dashboards/mod.rs) · 201 [documents.py](tests/documents.py) [parity_dash.py](tests/parity_dash.py)
  <br>Guards · `UseAppAuth` → `Transactional`
  <br>SQL · Both dashboard_templates, dashboards, project_dashboards
- [x] `POST /api/endpoints` · `EndpointController.FindAllEndpoints` → [src/details.rs](src/details.rs) · 200 [details.py](tests/details.py) [parity_follow.py](tests/parity_follow.py) [parity_ingest.py](tests/parity_ingest.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both endpoints_v2
- [x] `POST /api/endpoints/grouped` · `EndpointController.FindGroupedByEndpoint` → [src/groups.rs](src/groups.rs) · 200 [native.py](tests/native.py) [parity_follow.py](tests/parity_follow.py) [parity_ingest.py](tests/parity_ingest.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both endpoints_v2, slow_endpoints
- [x] `POST /api/endpoints/endpoint` · `EndpointController.FindByEndpoint` → [src/details.rs](src/details.rs) · 200 [details.py](tests/details.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both endpoints_v2
- [x] `POST /api/endpoints/chart` · `EndpointController.GetStackedChart` → [src/details.rs](src/details.rs) · 200 [details.py](tests/details.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both endpoints_v2
- [x] `GET /api/endpoints/slow` · `EndpointController.GetSlowEndpoint` → [src/account.rs](src/account.rs) · 200 [checks_telemetry.py](tests/checks_telemetry.py) [cli_positive.py](tests/cli_positive.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both slow_endpoints
- [x] `POST /api/endpoints/slow` · `EndpointController.SetSlowEndpoint` → [src/account.rs](src/account.rs) · 200 [checks_telemetry.py](tests/checks_telemetry.py) [members.py](tests/members.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `RequireWriteAccess`
  <br>SQL · Both slow_endpoints
- [x] `POST /api/endpoints/:endpointId` · `EndpointDetailController.GetEndpointDetail` → [src/details.rs](src/details.rs) · 200 [details.py](tests/details.py) [checks_telemetry.py](tests/checks_telemetry.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both endpoints_v2, exceptions_v2, spans_v2
- [x] `POST /api/tasks` · `TaskController.FindAllTasks` → [src/details.rs](src/details.rs) · 200 [details.py](tests/details.py) [cli_tables.py](tests/cli_tables.py) [mcp_reads.py](tests/mcp_reads.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both tasks_v2
- [x] `POST /api/tasks/grouped` · `TaskController.FindGroupedByTaskName` → [src/groups.rs](src/groups.rs) · 200 [native.py](tests/native.py) [parity_follow.py](tests/parity_follow.py) [traces.py](tests/traces.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both tasks_v2
- [x] `POST /api/tasks/task` · `TaskController.FindByTaskName` → [src/details.rs](src/details.rs) · 200 [details.py](tests/details.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both tasks_v2
- [x] `POST /api/tasks/:taskId` · `TaskDetailController.GetTaskDetail` → [src/details.rs](src/details.rs) · 200 [details.py](tests/details.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both exceptions_v2, spans_v2, tasks_v2
- [x] `GET /api/visitor-paths` · `getVisitorPaths` → [src/sessions/visitor.rs](src/sessions/visitor.rs) · 200 [visitor.py](tests/visitor.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both log_records
- [x] `GET /api/sessions/recording-reasons` · `SessionController.RecordingReasons` → [src/sessions/mod.rs](src/sessions/mod.rs) · 200 [details.py](tests/details.py) [objects.py](tests/objects.py) [progress.py](tests/progress.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both session_recording_reasons
- [x] `POST /api/sessions` · `SessionController.FindAllSessions` → [src/sessions/mod.rs](src/sessions/mod.rs) · 200 [details.py](tests/details.py) [objects.py](tests/objects.py) [parity_ingest.py](tests/parity_ingest.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both sdk_config_rules, session_recording_reasons, session_recordings, sessions
- [x] `POST /api/sessions/:sessionId` · `SessionDetailController.GetSessionDetail` → [src/sessions/mod.rs](src/sessions/mod.rs) · 200 [checks_telemetry.py](tests/checks_telemetry.py) [details.py](tests/details.py) [objects.py](tests/objects.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both exceptions_v2, session_recording_reasons, session_recordings, sessions
- [x] `GET /api/sessions/:sessionId/recording` · `SessionDetailController.GetSessionRecording` → [src/sessions/mod.rs](src/sessions/mod.rs) · 200 [checks_telemetry.py](tests/checks_telemetry.py) [details.py](tests/details.py) [objects.py](tests/objects.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both session_recordings, sessions
- [x] `GET /api/sessions/:sessionId/timeline` · `SessionTimelineController.Timeline` → [src/sessions/timeline.rs](src/sessions/timeline.rs) · 200 [checks_telemetry.py](tests/checks_telemetry.py) [details.py](tests/details.py) [objects.py](tests/objects.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both log_records, spans_v2
- [x] `POST /api/profiles/grouped` · `ProfileController.FindGroupedByService` → [src/profiles/read.rs](src/profiles/read.rs) · 200 [objects.py](tests/objects.py) [profiles.py](tests/profiles.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both profiles
- [x] `POST /api/profiles/series` · `ProfileController.GetSeries` → [src/profiles/read.rs](src/profiles/read.rs) · 200 [objects.py](tests/objects.py) [profiles.py](tests/profiles.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both profiling_samples
- [x] `POST /api/profiles/series/breakdown` · `ProfileController.GetSeriesBreakdown` → [src/profiles/read.rs](src/profiles/read.rs) · 200 [checks_telemetry.py](tests/checks_telemetry.py) [objects.py](tests/objects.py) [profiles.py](tests/profiles.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both profiling_samples
- [x] `POST /api/profiles/dimensions` · `ProfileController.DiscoverDimensions` → [src/profiles/read.rs](src/profiles/read.rs) · 200 [objects.py](tests/objects.py) [profiles.py](tests/profiles.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both profiling_samples
- [x] `POST /api/profiles/types` · `ProfileController.DiscoverTypes` → [src/profiles/read.rs](src/profiles/read.rs) · 200 [objects.py](tests/objects.py) [profiles.py](tests/profiles.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both profiling_samples
- [x] `POST /api/profiles/flamegraph` · `ProfileController.GetFlameGraph` → [src/profiles/read.rs](src/profiles/read.rs) · 200 [checks_telemetry.py](tests/checks_telemetry.py) [objects.py](tests/objects.py) [profiles.py](tests/profiles.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both profiling_samples, profiling_stacks
- [x] `POST /api/profiles/top` · `ProfileController.GetTopFunctions` → [src/profiles/read.rs](src/profiles/read.rs) · 200 [checks_telemetry.py](tests/checks_telemetry.py) [objects.py](tests/objects.py) [profiles.py](tests/profiles.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both profiling_samples, profiling_stacks
- [x] `POST /api/profiles/pprof` · `ProfileController.DownloadPprof` → [src/profiles/read.rs](src/profiles/read.rs) · 200 [objects.py](tests/objects.py) [profiles.py](tests/profiles.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both profiling_samples, profiling_stacks
- [x] `POST /api/profiles/labels` · `ProfileController.DiscoverLabels` → [src/profiles/read.rs](src/profiles/read.rs) · 200 [objects.py](tests/objects.py) [profiles.py](tests/profiles.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Rust only profiling_samples
- [x] `POST /api/ai-traces/grouped` · `AiTraceController.FindGroupedByTraceName` → [src/ai/mod.rs](src/ai/mod.rs) · 200 [ai.py](tests/ai.py) [objects.py](tests/objects.py) [parity_follow.py](tests/parity_follow.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both ai_traces_v2
- [x] `POST /api/ai-traces/trace` · `AiTraceController.FindByTraceName` → [src/ai/mod.rs](src/ai/mod.rs) · 200 [ai.py](tests/ai.py) [cli_tables.py](tests/cli_tables.py) [mcp_reads.py](tests/mcp_reads.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both ai_traces_v2
- [x] `POST /api/ai-traces/:traceId` · `AiTraceController.GetAiTraceDetail` → [src/ai/mod.rs](src/ai/mod.rs) · 200 [ai.py](tests/ai.py) [objects.py](tests/objects.py) [parity_ingest.py](tests/parity_ingest.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both ai_traces_v2, spans_v2 · Rust only exceptions_v2
- [x] `POST /api/ai-conversations/grouped` · `AiTraceController.FindConversations` → [src/ai/mod.rs](src/ai/mod.rs) · 200 [ai.py](tests/ai.py) [objects.py](tests/objects.py) [parity_follow.py](tests/parity_follow.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both ai_traces_v2
- [x] `POST /api/ai-conversations/conversation` · `AiTraceController.GetConversationDetail` → [src/ai/mod.rs](src/ai/mod.rs) · 200 [ai.py](tests/ai.py) [objects.py](tests/objects.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both ai_traces_v2
- [x] `POST /api/ai-users/grouped` · `AiTraceController.FindAiUsers` → [src/ai/mod.rs](src/ai/mod.rs) · 200 [ai.py](tests/ai.py) [objects.py](tests/objects.py) [parity_follow.py](tests/parity_follow.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both ai_traces_v2
- [x] `POST /api/distributed-traces/:traceId` · `DistributedTraceController.GetDistributedTrace` → [src/details.rs](src/details.rs) · 200 [details.py](tests/details.py) [ai.py](tests/ai.py) [checks_telemetry.py](tests/checks_telemetry.py)
  <br>Guards · `UseAppAuth`
  <br>SQL · Both ai_traces_v2, endpoints_v2, exceptions_v2, spans_v2, tasks_v2
- [x] `GET /api/otel/spans/:traceId/:spanId` · `GetOtelSpan` → [src/spans.rs](src/spans.rs) · 200 [native.py](tests/native.py) [traces.py](tests/traces.py) [contract.py](tests/contract.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both spans_v2
- [x] `POST /api/spans/search` · `SpanExplorerController.Search` → [src/spans.rs](src/spans.rs) · 200 [checks_telemetry.py](tests/checks_telemetry.py) [native.py](tests/native.py) [parity_ingest.py](tests/parity_ingest.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both spans_v2
- [x] `POST /api/spans/series` · `SpanExplorerController.Series` → [src/spans.rs](src/spans.rs) · 200 [charts.py](tests/charts.py) [checks_telemetry.py](tests/checks_telemetry.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both spans_v2
- [x] `POST /api/spans/distribution` · `SpanExplorerController.Distribution` → [src/spans.rs](src/spans.rs) · 200 [charts.py](tests/charts.py) [checks_telemetry.py](tests/checks_telemetry.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both spans_v2
- [x] `GET /api/spans/traces/:traceId` · `SpanExplorerController.GetTrace` → [src/spans.rs](src/spans.rs) · 200 [traces.py](tests/traces.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both spans_v2
- [x] `GET /api/spans/traces/:traceId/spans/:spanId/attributes` · `SpanExplorerController.GetSpanAttributes` → [src/spans.rs](src/spans.rs) · 200 [details.py](tests/details.py) [parity_ingest.py](tests/parity_ingest.py) [traces.py](tests/traces.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both spans_v2
- [x] `POST /api/logs` · `LogController.List` → [src/logs.rs](src/logs.rs) · 200 [contract.py](tests/contract.py) [client_logs.py](tests/client_logs.py) [client_metrics.py](tests/client_metrics.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both log_records
- [x] `POST /api/logs/histogram` · `LogController.Histogram` → [src/logs.rs](src/logs.rs) · 200 [checks_telemetry.py](tests/checks_telemetry.py) [contract.py](tests/contract.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both log_records
- [x] `POST /api/logs/attribute-series` · `LogController.AttributeSeries` → [src/logs.rs](src/logs.rs) · 200 [charts.py](tests/charts.py) [checks_telemetry.py](tests/checks_telemetry.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both log_records
- [x] `POST /api/logs/attribute-distribution` · `LogController.AttributeDistribution` → [src/logs.rs](src/logs.rs) · 200 [charts.py](tests/charts.py) [checks_telemetry.py](tests/checks_telemetry.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both log_records
- [x] `POST /api/exception-stack-traces` · `ExceptionStackTraceController.FindGrouppedExceptionStackTraces` → [src/issues.rs](src/issues.rs) · 200 [issues.py](tests/issues.py) [archive.py](tests/archive.py) [checks_telemetry.py](tests/checks_telemetry.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both archived_exceptions, exceptions_v2
- [x] `POST /api/exception-stack-traces/archive` · `ExceptionStackTraceController.ArchiveExceptions` → [src/issues.rs](src/issues.rs) · 200 [archive.py](tests/archive.py) [monitors.py](tests/monitors.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `RequireWriteAccess`
  <br>SQL · Both archived_exceptions, notification_outbox, page_notifications, pages
- [x] `POST /api/exception-stack-traces/unarchive` · `ExceptionStackTraceController.UnarchiveExceptions` → [src/issues.rs](src/issues.rs) · 200 [archive.py](tests/archive.py) [checks_telemetry.py](tests/checks_telemetry.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `RequireWriteAccess`
  <br>SQL · Both archived_exceptions
- [x] `POST /api/exception-stack-traces/by-id/:exceptionId` · `ExceptionStackTraceController.FindById` → [src/issues.rs](src/issues.rs) · 200 [issues.py](tests/issues.py) [checks_telemetry.py](tests/checks_telemetry.py) [native.py](tests/native.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both ai_traces_v2, endpoints_v2, exceptions_v2, session_recordings, spans_v2, tasks_v2
- [x] `POST /api/exception-stack-traces/:hash` · `ExceptionStackTraceController.FindByHash` → [src/issues.rs](src/issues.rs) · 200 [issues.py](tests/issues.py) [checks_telemetry.py](tests/checks_telemetry.py) [cli_tables.py](tests/cli_tables.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both ai_traces_v2, endpoints_v2, exceptions_v2, session_recordings, tasks_v2
- [x] `POST /api/login` · `AuthController.Login` → [src/auth.rs](src/auth.rs) · 200 [contract.py](tests/contract.py) [accounts.py](tests/accounts.py) [agent_connections.py](tests/agent_connections.py)
  <br>Guards · `RateLimitPerIP(10, time.Minute)` → `BufferAuthBody` → `Transactional`
  <br>SQL · Both refresh_tokens
- [x] `POST /api/register` · `AuthController.Register` → [src/auth.rs](src/auth.rs) · 201 [contract.py](tests/contract.py) [accounts.py](tests/accounts.py) [agent_connections.py](tests/agent_connections.py)
  <br>Guards · `RateLimitPerIP(10, time.Minute)` → `BufferAuthBody` → `Transactional`
  <br>SQL · Both dashboard_templates, dashboards, project_dashboards
- [x] `GET /api/me/login-bundle` · `AuthController.LoginBundle` → [src/account.rs](src/account.rs) · 200 [contract.py](tests/contract.py)
  <br>Guards · `UseAppAuth` → `Transactional`
  <br>SQL · Both organization_users, organizations, project_user_roles, projects, users
- [x] `GET /api/me/invitations` · `InvitationController.ListMine` → [src/recovery.rs](src/recovery.rs) · 200 [accounts.py](tests/accounts.py)
  <br>Guards · `UseAppAuth` → `Transactional`
  <br>SQL · Both invitations
- [x] `POST /api/me/invitations/:id/accept` · `InvitationController.AcceptMine` → [src/recovery.rs](src/recovery.rs) · 200 [accounts.py](tests/accounts.py)
  <br>Guards · `UseAppAuth` → `Transactional`
  <br>SQL · Both invitations
- [x] `GET /api/me/agent-connections` · `AgentConnectionController.List` → [src/tokens.rs](src/tokens.rs) · 200 [agent_connections.py](tests/agent_connections.py) [checks_accounts.py](tests/checks_accounts.py)
  <br>Guards · `UseAppAuth`
  <br>SQL · Both oauth_clients, refresh_tokens
- [x] `GET /api/me/preferences` · `UserPreferenceController.Get` → [src/account.rs](src/account.rs) · 200 [contract.py](tests/contract.py)
  <br>Guards · `UseAppAuth` → `Transactional`
  <br>SQL · Both user_preferences
- [x] `PUT /api/me/preferences/span-viewer` · `UserPreferenceController.PutSpanViewer` → [src/account.rs](src/account.rs) · 200 [contract.py](tests/contract.py)
  <br>Guards · `UseAppAuth` → `Transactional`
  <br>SQL · Both user_preferences
- [x] `PUT /api/me/preferences/language` · `UserPreferenceController.PutLanguage` → [src/account.rs](src/account.rs) · 200 [contract.py](tests/contract.py)
  <br>Guards · `UseAppAuth` → `Transactional`
  <br>SQL · Both user_preferences
- [x] `GET /api/auth/providers` · `OAuthController.ListProviders` → [src/sso.rs](src/sso.rs) · 200 [sso.py](tests/sso.py)
  <br>SQL · No shared domain SQL observed
- [x] `GET /api/auth/start/:provider` · `OAuthController.Begin` → [src/sso.rs](src/sso.rs) · 307 [sso.py](tests/sso.py)
  <br>Guards · `RateLimitPerIP(20, time.Minute)` → `Transactional`
  <br>SQL · Both oauth_sessions
- [x] `GET /api/auth/callback/:provider` · `OAuthController.Callback` → [src/sso.rs](src/sso.rs) · 303 [sso.py](tests/sso.py)
  <br>Guards · `RateLimitPerIP(20, time.Minute)` → `Transactional`
  <br>SQL · Both oauth_sessions
- [x] `POST /api/auth/finish-setup` · `OAuthController.FinishSetup` → [src/sso.rs](src/sso.rs) · 201 [sso.py](tests/sso.py)
  <br>Guards · `UseAppAuth` → `Transactional`
  <br>SQL · Both dashboard_templates, dashboards, project_dashboards
- [x] `POST /api/auth/device/authorize` · `DeviceAuthController.Authorize` → [src/device.rs](src/device.rs) · 200 [device.py](tests/device.py) [agent_connections.py](tests/agent_connections.py) [checks_accounts.py](tests/checks_accounts.py)
  <br>Guards · `OAuthCors` → `RateLimitPerIP(10, time.Minute)` → `BufferAuthBody`
  <br>SQL · Both device_authorizations
- [x] `OPTIONS /api/auth/device/authorize` · `OAuthCors` → [src/routes.rs](src/routes.rs) · 204 [origin.py](tests/origin.py)
- [x] `POST /api/auth/device/token` · `DeviceAuthController.Token` → [src/auth.rs](src/auth.rs) · 200 [device.py](tests/device.py)
  <br>Guards · `OAuthCors` → `tokenRateLimit` → `BufferAuthBody`
  <br>SQL · Both device_authorizations, refresh_tokens
- [x] `OPTIONS /api/auth/device/token` · `OAuthCors` → [src/routes.rs](src/routes.rs) · 204 [origin.py](tests/origin.py)
- [x] `POST /api/auth/token` · `DeviceAuthController.Token` → [src/auth.rs](src/auth.rs) · 200 [agent_connections.py](tests/agent_connections.py) [checks_accounts.py](tests/checks_accounts.py) [device.py](tests/device.py)
  <br>Guards · `OAuthCors` → `tokenRateLimit` → `BufferAuthBody`
  <br>SQL · Both authorization_codes, device_authorizations, refresh_tokens
- [x] `OPTIONS /api/auth/token` · `OAuthCors` → [src/routes.rs](src/routes.rs) · 204 [origin.py](tests/origin.py)
- [x] `POST /api/auth/logout` · `DeviceAuthController.Logout` → [src/auth.rs](src/auth.rs) · 200 [agent_connections.py](tests/agent_connections.py) [parity_ops.py](tests/parity_ops.py) [cli_positive.py](tests/cli_positive.py)
  <br>Guards · `OAuthCors` → `RateLimitPerIP(20, time.Minute)` → `BufferAuthBody`
  <br>SQL · Both refresh_tokens
- [x] `OPTIONS /api/auth/logout` · `OAuthCors` → [src/routes.rs](src/routes.rs) · 204 [origin.py](tests/origin.py)
- [x] `GET /api/device` · `DeviceAuthController.Lookup` → [src/device.rs](src/device.rs) · 200 [device.py](tests/device.py)
  <br>Guards · `UseAppAuth`
  <br>SQL · Both device_authorizations
- [x] `POST /api/device/approve` · `DeviceAuthController.Approve` → [src/device.rs](src/device.rs) · 200 [device.py](tests/device.py) [agent_connections.py](tests/agent_connections.py) [checks_accounts.py](tests/checks_accounts.py)
  <br>Guards · `UseAppAuth` → `Transactional`
  <br>SQL · Both device_authorizations
- [x] `POST /api/device/deny` · `DeviceAuthController.Deny` → [src/device.rs](src/device.rs) · 200 [device.py](tests/device.py) [agent_connections.py](tests/agent_connections.py) [checks_accounts.py](tests/checks_accounts.py)
  <br>Guards · `UseAppAuth` → `Transactional`
  <br>SQL · Both device_authorizations
- [x] `POST /api/oauth/register` · `OauthAuthorizeController.Register` → [src/oauth.rs](src/oauth.rs) · 201 [agent_connections.py](tests/agent_connections.py) [checks_accounts.py](tests/checks_accounts.py) [device.py](tests/device.py)
  <br>Guards · `OAuthCors` → `RateLimitPerIP(10, time.Minute)` → `BufferAuthBody` → `Transactional`
  <br>SQL · Both oauth_clients
- [x] `OPTIONS /api/oauth/register` · `OAuthCors` → [src/routes.rs](src/routes.rs) · 204 [origin.py](tests/origin.py)
- [x] `GET /api/oauth/client` · `OauthAuthorizeController.Lookup` → [src/oauth.rs](src/oauth.rs) · 200 [device.py](tests/device.py)
  <br>Guards · `UseAppAuth`
  <br>SQL · Both oauth_clients
- [x] `POST /api/oauth/approve` · `OauthAuthorizeController.Approve` → [src/oauth.rs](src/oauth.rs) · 200 [agent_connections.py](tests/agent_connections.py) [device.py](tests/device.py)
  <br>Guards · `UseAppAuth` → `Transactional`
  <br>SQL · Both authorization_codes, oauth_clients
- [x] `POST /api/oauth/deny` · `OauthAuthorizeController.Deny` → [src/oauth.rs](src/oauth.rs) · 200 [device.py](tests/device.py)
  <br>Guards · `UseAppAuth`
  <br>SQL · Both oauth_clients
- [x] `POST /api/personal-access-tokens` · `PATController.Create` → [src/tokens.rs](src/tokens.rs) · 201 [tokens.py](tests/tokens.py) [agent_connections.py](tests/agent_connections.py) [checks_dashboards.py](tests/checks_dashboards.py)
  <br>Guards · `UseAppAuth` → `Transactional`
  <br>SQL · Both agent_write_events, organization_users, organizations, personal_access_tokens, projects, users
- [x] `GET /api/personal-access-tokens` · `PATController.List` → [src/tokens.rs](src/tokens.rs) · 200 [tokens.py](tests/tokens.py) [agent_connections.py](tests/agent_connections.py) [parity_ops.py](tests/parity_ops.py)
  <br>Guards · `UseAppAuth`
  <br>SQL · Both personal_access_tokens, users
- [x] `DELETE /api/personal-access-tokens/:id` · `PATController.Revoke` → [src/tokens.rs](src/tokens.rs) · 200 [tokens.py](tests/tokens.py)
  <br>Guards · `UseAppAuth` → `Transactional`
  <br>SQL · Both personal_access_tokens
- [x] `POST /api/setup-tokens` · `SetupTokenController.Create` → [src/setup.rs](src/setup.rs) · 201 [checks_sdk_setup.py](tests/checks_sdk_setup.py) [setup_flow.py](tests/setup_flow.py) [cli_positive.py](tests/cli_positive.py)
  <br>Guards · `UseAppAuth` → `RateLimitPerUser(10, time.Hour)` → `Transactional`
  <br>SQL · Both setup_tokens
- [x] `GET /api/setup/session` · `SetupController.GetSession` → [src/setup.rs](src/setup.rs) · 200 [setup_flow.py](tests/setup_flow.py)
  <br>Guards · `RateLimitPerIP(60, time.Minute)` → `UseSetupAuth` → `Transactional`
  <br>SQL · Both setup_tokens
- [x] `PUT /api/setup/plan` · `SetupController.SubmitPlan` → [src/setup.rs](src/setup.rs) · 200 [checks_sdk_setup.py](tests/checks_sdk_setup.py) [setup_flow.py](tests/setup_flow.py)
  <br>Guards · `RateLimitPerIP(20, time.Minute)` → `UseSetupAuth` → `Transactional`
  <br>SQL · Both setup_plans, setup_tokens
- [x] `GET /api/setup/plan` · `SetupController.GetPlan` → [src/setup.rs](src/setup.rs) · 200 [setup_flow.py](tests/setup_flow.py)
  <br>Guards · `RateLimitPerIP(60, time.Minute)` → `UseSetupAuth` → `Transactional`
  <br>SQL · Both setup_plans, setup_tokens
- [x] `GET /api/setup/drafts` · `SetupController.ListDraft` → [src/setup.rs](src/setup.rs) · 200 [checks_sdk_setup.py](tests/checks_sdk_setup.py) [setup_flow.py](tests/setup_flow.py) [cli_positive.py](tests/cli_positive.py)
  <br>Guards · `UseAppAuth` → `RateLimitPerUser(60, time.Minute)` → `Transactional`
  <br>SQL · Both setup_plans
- [x] `POST /api/setup/drafts/:id/approve` · `SetupController.ApproveDraft` → [src/setup.rs](src/setup.rs) · 200 [setup_flow.py](tests/setup_flow.py) [cli_positive.py](tests/cli_positive.py)
  <br>Guards · `UseAppAuth` → `Transactional`
  <br>SQL · Both dashboard_templates, dashboards, project_dashboards, setup_plans
- [x] `POST /api/setup/drafts/:id/reject` · `SetupController.RejectDraft` → [src/setup.rs](src/setup.rs) · 200 [checks_sdk_setup.py](tests/checks_sdk_setup.py) [setup_flow.py](tests/setup_flow.py)
  <br>Guards · `UseAppAuth` → `Transactional`
  <br>SQL · Both setup_plans
- [x] `GET /api/has-organizations` · `AuthController.HasOrganizations` → [src/main.rs](src/main.rs) · 200 [contract.py](tests/contract.py) [accounts.py](tests/accounts.py) [agent_connections.py](tests/agent_connections.py)
  <br>Guards · `Transactional`
  <br>SQL · Both organizations
- [x] `POST /api/forgot-password` · `PasswordResetController.ForgotPassword` → [src/recovery.rs](src/recovery.rs) · 200 [accounts.py](tests/accounts.py)
  <br>Guards · `RateLimitPerIP(5, time.Minute)` → `BufferAuthBody` → `Transactional`
  <br>SQL · Both users
- [x] `GET /api/password-reset/:token` · `PasswordResetController.ValidateToken` → [src/recovery.rs](src/recovery.rs) · 200 [accounts.py](tests/accounts.py) [self_export.py](tests/self_export.py) [self_monitor.py](tests/self_monitor.py)
  <br>Guards · `RateLimitPerIP(30, time.Minute)`
  <br>SQL · Both users
- [x] `POST /api/password-reset/:token` · `PasswordResetController.ResetPassword` → [src/recovery.rs](src/recovery.rs) · 200 [accounts.py](tests/accounts.py)
  <br>Guards · `RateLimitPerIP(10, time.Minute)` → `BufferAuthBody` → `Transactional`
  <br>SQL · Both users
- [x] `POST /api/organizations` · `OrganizationController.Create` → [src/sso.rs](src/sso.rs) · 201 [sso.py](tests/sso.py)
  <br>Guards · `UseAppAuth` → `Transactional`
  <br>SQL · Both organization_users, organizations
- [x] `GET /api/organizations/:organizationId/settings` · `OrganizationController.GetSettings` → [src/members.rs](src/members.rs) · 200 [accounts.py](tests/accounts.py)
  <br>Guards · `UseAppAuth` → `RequireAdminAccess`
  <br>SQL · Both invitations
- [x] `PUT /api/organizations/:organizationId/settings` · `OrganizationController.UpdateSettings` → [src/members.rs](src/members.rs) · 200 [accounts.py](tests/accounts.py)
  <br>Guards · `UseAppAuth` → `RequireAdminAccess` → `Transactional`
  <br>SQL · Both organization_users, organizations
- [x] `GET /api/organizations/:organizationId/members` · `OrganizationController.GetMembers` → [src/members.rs](src/members.rs) · 200 [members.py](tests/members.py)
  <br>Guards · `UseAppAuth` → `RequireAdminAccess`
  <br>SQL · Both organization_users, users
- [x] `PUT /api/organizations/:organizationId/agent-access` · `OrganizationController.UpdateAgentAccess` → [src/members.rs](src/members.rs) · 200 [members.py](tests/members.py) [agent_connections.py](tests/agent_connections.py) [checks_dashboards.py](tests/checks_dashboards.py)
  <br>Guards · `UseAppAuth` → `RequireAdminAccess` → `Transactional`
  <br>SQL · Both organization_users, organizations
- [x] `GET /api/organizations/:organizationId/agent-activity` · `OrganizationController.AgentActivity` → [src/members.rs](src/members.rs) · 200 [members.py](tests/members.py) [status_pages.py](tests/status_pages.py)
  <br>Guards · `UseAppAuth` → `RequireAdminAccess` → `Transactional`
  <br>SQL · Both oauth_clients
- [x] `PUT /api/organizations/:organizationId/members/:userId` · `MemberController.UpdateRole` → [src/members.rs](src/members.rs) · 200 [members.py](tests/members.py)
  <br>Guards · `UseAppAuth` → `RequireAdminAccess` → `Transactional`
  <br>SQL · Both organization_users
- [x] `DELETE /api/organizations/:organizationId/members/:userId` · `MemberController.RemoveMember` → [src/members.rs](src/members.rs) · 200 [accounts.py](tests/accounts.py)
  <br>Guards · `UseAppAuth` → `RequireAdminAccess` → `Transactional`
  <br>SQL · Both oncall_overrides, oncall_schedules, team_members, teams
- [x] `GET /api/organizations/:organizationId/members/:userId/project-roles` · `MemberController.GetProjectRoles` → [src/members.rs](src/members.rs) · 200 [members.py](tests/members.py)
  <br>Guards · `UseAppAuth` → `RequireAdminAccess` → `Transactional`
  <br>SQL · Both organization_users, project_user_roles, projects
- [x] `PUT /api/organizations/:organizationId/members/:userId/project-roles/:projectId` · `MemberController.UpdateProjectRole` → [src/members.rs](src/members.rs) · 200 [members.py](tests/members.py) [checks_dashboards.py](tests/checks_dashboards.py) [parity_dash.py](tests/parity_dash.py)
  <br>Guards · `UseAppAuth` → `RequireAdminAccess` → `Transactional`
  <br>SQL · Both organization_users, project_user_roles, projects
- [x] `POST /api/organizations/:organizationId/invitations` · `InvitationController.InviteUser` → [src/recovery.rs](src/recovery.rs) · 201 [accounts.py](tests/accounts.py) [checks_accounts.py](tests/checks_accounts.py)
  <br>Guards · `UseAppAuth` → `RequireAdminAccess` → `Transactional`
  <br>SQL · Both invitations
- [x] `GET /api/organizations/:organizationId/invitations` · `InvitationController.ListInvitations` → [src/recovery.rs](src/recovery.rs) · 200 [accounts.py](tests/accounts.py)
  <br>Guards · `UseAppAuth` → `RequireAdminAccess`
  <br>SQL · Both invitations
- [x] `DELETE /api/organizations/:organizationId/invitations/:id` · `InvitationController.RevokeInvitation` → [src/recovery.rs](src/recovery.rs) · 200 [accounts.py](tests/accounts.py)
  <br>Guards · `UseAppAuth` → `RequireAdminAccess` → `Transactional`
  <br>SQL · Both invitations
- [x] `GET /api/invitations/:token` · `InvitationController.GetInvitationInfo` → [src/recovery.rs](src/recovery.rs) · 200 [accounts.py](tests/accounts.py)
  <br>Guards · `RateLimitPerIP(30, time.Minute)`
  <br>SQL · Both invitations
- [x] `POST /api/invitations/:token/accept` · `InvitationController.AcceptInvitation` → [src/recovery.rs](src/recovery.rs) · 201 [accounts.py](tests/accounts.py)
  <br>Guards · `RateLimitPerIP(10, time.Minute)` → `BufferAuthBody` → `Transactional`
  <br>SQL · Both invitations
- [x] `POST /api/invitations/:token/accept-existing` · `InvitationController.AcceptExistingUser` → [src/recovery.rs](src/recovery.rs) · 200 [accounts.py](tests/accounts.py)
  <br>Guards · `UseAppAuth` → `Transactional`
  <br>SQL · Both invitations
- [x] `POST /api/projects/source-map-token` · `ProjectController.GenerateSourceMapToken` → [src/main.rs](src/main.rs) · 200 [checks_sdk_setup.py](tests/checks_sdk_setup.py) [dwarf.py](tests/dwarf.py) [mobile.py](tests/mobile.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `RequireWriteAccess`
  <br>SQL · Both organization_users, project_user_roles, projects
- [x] `POST /api/sourcemaps/upload` · `SourceMapController.Upload` → [src/symbols.rs](src/symbols.rs) · 200 [symbols.py](tests/symbols.py) [checks_sdk_setup.py](tests/checks_sdk_setup.py) [objects.py](tests/objects.py)
  <br>Guards · `UseSourceMapAuth` → `UploadAdmission`
  <br>SQL · No shared domain SQL observed
- [x] `POST /api/symbols/upload` · `SymbolsController.Upload` → [src/symbols.rs](src/symbols.rs) · 200 [symbols.py](tests/symbols.py) [dwarf.py](tests/dwarf.py) [mobile.py](tests/mobile.py)
  <br>Guards · `UseSourceMapAuth` → `UploadAdmission`
  <br>SQL · No shared domain SQL observed
- [x] `GET /api/notification-channels` · `NotificationChannelController.List` → [src/monitor/mod.rs](src/monitor/mod.rs) · 200 [checks_alerting.py](tests/checks_alerting.py) [monitors.py](tests/monitors.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `Transactional`
  <br>SQL · Both notification_channels
- [x] `POST /api/notification-channels` · `NotificationChannelController.Create` → [src/monitor/mod.rs](src/monitor/mod.rs) · 201 [alerts.py](tests/alerts.py) [channels.py](tests/channels.py) [checks_alerting.py](tests/checks_alerting.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `RequireWriteAccess` → `Transactional`
  <br>SQL · Both escalation_policies, notification_channels
- [x] `PUT /api/notification-channels/:id` · `NotificationChannelController.Update` → [src/monitor/mod.rs](src/monitor/mod.rs) · 200 [checks_alerting.py](tests/checks_alerting.py) [monitors.py](tests/monitors.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `RequireWriteAccess` → `Transactional`
  <br>SQL · Both escalation_policies, notification_channels
- [x] `DELETE /api/notification-channels/:id` · `NotificationChannelController.Delete` → [src/monitor/mod.rs](src/monitor/mod.rs) · 200 [checks_alerting.py](tests/checks_alerting.py) [monitors.py](tests/monitors.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `RequireWriteAccess` → `Transactional`
  <br>SQL · Both notification_channels
- [x] `POST /api/notification-channels/:id/test` · `NotificationChannelController.Test` → [src/monitor/mod.rs](src/monitor/mod.rs) · 200 [channels.py](tests/channels.py) [checks_oncall.py](tests/checks_oncall.py) [mcp_reads.py](tests/mcp_reads.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `RequireWriteAccess`
  <br>SQL · Both escalation_policies, notification_channels, pages
- [x] `GET /api/notification-rules` · `NotificationRuleController.List` → [src/monitor/mod.rs](src/monitor/mod.rs) · 200 [checks_alerting.py](tests/checks_alerting.py) [monitors.py](tests/monitors.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `Transactional`
  <br>SQL · Both notification_channels, notification_rules
- [x] `POST /api/notification-rules` · `NotificationRuleController.Create` → [src/monitor/mod.rs](src/monitor/mod.rs) · 201 [alerts.py](tests/alerts.py) [channels.py](tests/channels.py) [checks_alerting.py](tests/checks_alerting.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `RequireWriteAccess` → `Transactional`
  <br>SQL · Both notification_channels, notification_rules, slos
- [x] `PUT /api/notification-rules/:id` · `NotificationRuleController.Update` → [src/monitor/mod.rs](src/monitor/mod.rs) · 200 [checks_alerting.py](tests/checks_alerting.py) [monitors.py](tests/monitors.py) [series.py](tests/series.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `RequireWriteAccess` → `Transactional`
  <br>SQL · Both notification_channels, notification_outbox, notification_rule_firing, notification_rule_states, notification_rules, pages, slos · Rust only page_notifications
- [x] `DELETE /api/notification-rules/:id` · `NotificationRuleController.Delete` → [src/monitor/mod.rs](src/monitor/mod.rs) · 200 [checks_alerting.py](tests/checks_alerting.py) [monitors.py](tests/monitors.py) [series.py](tests/series.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `RequireWriteAccess` → `Transactional`
  <br>SQL · Both notification_outbox, notification_rule_firing, notification_rules, pages · Rust only notification_rule_states, page_notifications
- [x] `POST /api/notification-rules/:id/toggle` · `NotificationRuleController.Toggle` → [src/monitor/mod.rs](src/monitor/mod.rs) · 200 [checks_alerting.py](tests/checks_alerting.py) [monitors.py](tests/monitors.py) [series.py](tests/series.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `RequireWriteAccess` → `Transactional`
  <br>SQL · Both notification_outbox, notification_rule_firing, notification_rules, pages · Rust only notification_rule_states, page_notifications
- [x] `POST /api/notification-rules/:id/snooze` · `NotificationRuleController.Snooze` → [src/monitor/mod.rs](src/monitor/mod.rs) · 200 [checks_alerting.py](tests/checks_alerting.py) [monitors.py](tests/monitors.py) [runner.py](tests/runner.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `RequireWriteAccess` → `Transactional`
  <br>SQL · Both notification_rules
- [x] `POST /api/notification-history` · `NotificationHistoryController.List` → [src/monitor/mod.rs](src/monitor/mod.rs) · 200 [channels.py](tests/channels.py) [checks_alerting.py](tests/checks_alerting.py) [monitors.py](tests/monitors.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both fired_notifications
- [x] `GET /api/synthetics/checks` · `SyntheticCheckController.List` → [src/monitor/mod.rs](src/monitor/mod.rs) · 200 [mcp_writes.py](tests/mcp_writes.py) [monitors.py](tests/monitors.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `Transactional`
  <br>SQL · Both synthetic_checks
- [x] `POST /api/synthetics/overview` · `SyntheticCheckController.Overview` → [src/monitor/mod.rs](src/monitor/mod.rs) · 200 [monitors.py](tests/monitors.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `Transactional`
  <br>SQL · Both check_results, synthetic_checks
- [x] `POST /api/synthetics/checks` · `SyntheticCheckController.Create` → [src/monitor/mod.rs](src/monitor/mod.rs) · 201 [checks_alerting.py](tests/checks_alerting.py) [checks_monitors.py](tests/checks_monitors.py) [cli_errors.py](tests/cli_errors.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `RequireWriteAccess` → `Transactional`
  <br>SQL · Both synthetic_checks
- [x] `GET /api/synthetics/checks/:id` · `SyntheticCheckController.Get` → [src/monitor/mod.rs](src/monitor/mod.rs) · 200 [monitors.py](tests/monitors.py) [objects.py](tests/objects.py) [runner.py](tests/runner.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `Transactional`
  <br>SQL · Both check_incidents, incident_updates, post_mortems, synthetic_checks
- [x] `PUT /api/synthetics/checks/:id` · `SyntheticCheckController.Update` → [src/monitor/mod.rs](src/monitor/mod.rs) · 200 [checks_monitors.py](tests/checks_monitors.py) [monitor_host.py](tests/monitor_host.py) [monitors.py](tests/monitors.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `RequireWriteAccess` → `Transactional`
  <br>SQL · Both check_runs, synthetic_checks
- [x] `DELETE /api/synthetics/checks/:id` · `SyntheticCheckController.Delete` → [src/monitor/mod.rs](src/monitor/mod.rs) · 200 [monitors.py](tests/monitors.py) [runner.py](tests/runner.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `RequireWriteAccess` → `Transactional`
  <br>SQL · Both notification_outbox, notification_rules, pages, synthetic_checks · Go only notification_channels · Rust only page_notifications
- [x] `POST /api/synthetics/checks/:id/run` · `SyntheticCheckController.RunNow` → [src/monitor/mod.rs](src/monitor/mod.rs) · 200 [monitor_host.py](tests/monitor_host.py) [monitors.py](tests/monitors.py) [objects.py](tests/objects.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `RequireWriteAccess` → `Transactional`
  <br>SQL · Both check_runs, synthetic_checks
- [x] `POST /api/synthetics/checks/:id/results` · `SyntheticCheckController.Results` → [src/monitor/mod.rs](src/monitor/mod.rs) · 200 [monitor_host.py](tests/monitor_host.py) [monitors.py](tests/monitors.py) [objects.py](tests/objects.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both check_results
- [x] `GET /api/synthetics/screenshot` · `SyntheticCheckController.Screenshot` → [src/monitor/runner.rs](src/monitor/runner.rs) · 200 [runner.py](tests/runner.py) [objects.py](tests/objects.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both organization_users, projects
- [x] `GET /api/synthetics/output` · `SyntheticCheckController.Output` → [src/monitor/runner.rs](src/monitor/runner.rs) · 200 [runner.py](tests/runner.py) [objects.py](tests/objects.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both organization_users, projects
- [x] `POST /api/synthetics/checks/:id/series` · `SyntheticCheckController.Series` → [src/monitor/mod.rs](src/monitor/mod.rs) · 200 [monitors.py](tests/monitors.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both check_results
- [x] `GET /api/synthetics/open-count` · `SyntheticCheckController.OpenCount` → [src/monitor/mod.rs](src/monitor/mod.rs) · 200 [monitors.py](tests/monitors.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `Transactional`
  <br>SQL · Both synthetic_checks
- [x] `GET /api/slos` · `SLOController.List` → [src/slo/mod.rs](src/slo/mod.rs) · 200 [slo.py](tests/slo.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `Transactional`
  <br>SQL · Both slos
- [x] `POST /api/slos` · `SLOController.Create` → [src/slo/mod.rs](src/slo/mod.rs) · 201 [alerts.py](tests/alerts.py) [checks_alerting.py](tests/checks_alerting.py) [mcp_reads.py](tests/mcp_reads.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `RequireWriteAccess` → `Transactional`
  <br>SQL · Both slos, synthetic_checks
- [x] `GET /api/slos/breached-count` · `SLOController.BreachedCount` → [src/slo/mod.rs](src/slo/mod.rs) · 200 [slo.py](tests/slo.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `Transactional`
  <br>SQL · Both slos
- [x] `POST /api/slos/preview` · `SLOController.Preview` → [src/slo/mod.rs](src/slo/mod.rs) · 200 [checks_alerting.py](tests/checks_alerting.py) [parity_dash.py](tests/parity_dash.py) [slo.py](tests/slo.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both check_results, endpoints_v2, exceptions_v2, log_records, metric_histograms, metric_points, metric_registry, sessions, spans_v2, tasks_v2
- [x] `GET /api/slos/:id` · `SLOController.Get` → [src/slo/mod.rs](src/slo/mod.rs) · 200 [checks_alerting.py](tests/checks_alerting.py) [parity_dash.py](tests/parity_dash.py) [slo.py](tests/slo.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `Transactional`
  <br>SQL · Both notification_channels, notification_rules, slos
- [x] `PUT /api/slos/:id` · `SLOController.Update` → [src/slo/mod.rs](src/slo/mod.rs) · 200 [alerts.py](tests/alerts.py) [checks_alerting.py](tests/checks_alerting.py) [parity_dash.py](tests/parity_dash.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `RequireWriteAccess` → `Transactional`
  <br>SQL · Both slos · Rust only slo_buckets
- [x] `DELETE /api/slos/:id` · `SLOController.Delete` → [src/slo/mod.rs](src/slo/mod.rs) · 200 [slo.py](tests/slo.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `RequireWriteAccess` → `Transactional`
  <br>SQL · Both notification_channels, notification_rules, slo_buckets, slos
- [x] `POST /api/slos/:id/series` · `SLOController.Series` → [src/slo/mod.rs](src/slo/mod.rs) · 200 [checks_alerting.py](tests/checks_alerting.py) [parity_dash.py](tests/parity_dash.py) [parity_follow.py](tests/parity_follow.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess`
  <br>SQL · Both slo_buckets
- [x] `POST /api/runners/poll` · `SyntheticRunnerController.Poll` → [src/monitor/runner.rs](src/monitor/runner.rs) · 200 [runner.py](tests/runner.py) [objects.py](tests/objects.py)
  <br>Guards · `UseRunnerAuth`
  <br>SQL · Both check_runs, synthetic_checks, synthetic_runners
- [x] `POST /api/runners/results/:runId` · `SyntheticRunnerController.Result` → [src/monitor/runner.rs](src/monitor/runner.rs) · 200 [runner.py](tests/runner.py) [objects.py](tests/objects.py)
  <br>Guards · `UseRunnerAuth`
  <br>SQL · Both check_incidents, check_results, check_runs, escalation_policies, fired_notifications, incident_updates, notification_channels, notification_outbox, notification_rules, pages, synthetic_checks, synthetic_runners · Rust only page_notifications
- [x] `GET /api/organizations/:organizationId/status-pages` · `StatusPageController.List` → [src/monitor/status.rs](src/monitor/status.rs) · 200 [checks_monitors.py](tests/checks_monitors.py) [mcp_writes.py](tests/mcp_writes.py) [objects.py](tests/objects.py)
  <br>Guards · `UseAppAuth` → `RequireOrganizationAccess` → `Transactional`
  <br>SQL · Both status_pages
- [x] `POST /api/organizations/:organizationId/status-pages` · `StatusPageController.Create` → [src/monitor/status.rs](src/monitor/status.rs) · 201 [checks_monitors.py](tests/checks_monitors.py) [cli_errors.py](tests/cli_errors.py) [cli_tables.py](tests/cli_tables.py)
  <br>Guards · `UseAppAuth` → `RequireAdminAccess` → `Transactional`
  <br>SQL · Both status_pages, synthetic_checks
- [x] `PUT /api/organizations/:organizationId/status-pages/:id` · `StatusPageController.Update` → [src/monitor/status.rs](src/monitor/status.rs) · 200 [checks_monitors.py](tests/checks_monitors.py) [objects.py](tests/objects.py) [status_pages.py](tests/status_pages.py)
  <br>Guards · `UseAppAuth` → `RequireAdminAccess` → `Transactional`
  <br>SQL · Both status_pages, synthetic_checks
- [x] `DELETE /api/organizations/:organizationId/status-pages/:id` · `StatusPageController.Delete` → [src/monitor/status.rs](src/monitor/status.rs) · 200 [checks_monitors.py](tests/checks_monitors.py) [objects.py](tests/objects.py) [status_pages.py](tests/status_pages.py)
  <br>Guards · `UseAppAuth` → `RequireAdminAccess` → `Transactional`
  <br>SQL · Both status_pages
- [x] `POST /api/organizations/:organizationId/status-pages/:id/logo` · `StatusPageController.UploadLogo` → [src/monitor/status.rs](src/monitor/status.rs) · 200 [objects.py](tests/objects.py) [status_pages.py](tests/status_pages.py)
  <br>Guards · `UseAppAuth` → `RequireAdminAccess` → `Transactional`
  <br>SQL · Both status_pages
- [x] `GET /api/organizations/:organizationId/overview/servers` · `OrganizationOverviewController.Servers` → [src/overview.rs](src/overview.rs) · 200 [overview.py](tests/overview.py)
  <br>Guards · `UseAppAuth` → `RequireOrganizationAccess`
  <br>SQL · Both dashboards, metric_points, project_dashboards
- [x] `POST /api/organizations/:organizationId/overview/issues` · `OrganizationOverviewController.Issues` → [src/overview.rs](src/overview.rs) · 200 [overview.py](tests/overview.py) [checks_oncall.py](tests/checks_oncall.py)
  <br>Guards · `UseAppAuth` → `RequireOrganizationAccess`
  <br>SQL · Both archived_exceptions, exceptions_v2 · Rust only dashboards, project_dashboards
- [x] `POST /api/organizations/:organizationId/overview/pages` · `OrganizationOverviewController.Pages` → [src/overview.rs](src/overview.rs) · 200 [checks_oncall.py](tests/checks_oncall.py) [paging.py](tests/paging.py)
  <br>Guards · `UseAppAuth` → `RequireOrganizationAccess` → `Transactional`
  <br>SQL · Both pages
- [x] `GET /api/organizations/:organizationId/overview/counts` · `OrganizationOverviewController.Counts` → [src/overview.rs](src/overview.rs) · 200 [objects.py](tests/objects.py) [status_pages.py](tests/status_pages.py)
  <br>Guards · `UseAppAuth` → `RequireOrganizationAccess` → `Transactional`
  <br>SQL · Both pages, synthetic_checks
- [x] `POST /api/organizations/:organizationId/overview/incidents` · `OrganizationOverviewController.Incidents` → [src/overview.rs](src/overview.rs) · 200 [checks_oncall.py](tests/checks_oncall.py) [objects.py](tests/objects.py) [status_pages.py](tests/status_pages.py)
  <br>Guards · `UseAppAuth` → `RequireOrganizationAccess` → `Transactional`
  <br>SQL · Both check_incidents, incident_updates, post_mortems, status_pages, synthetic_checks
- [x] `GET /api/organizations/:organizationId/overview/monitors` · `OrganizationOverviewController.Monitors` → [src/overview.rs](src/overview.rs) · 200 [objects.py](tests/objects.py) [status_pages.py](tests/status_pages.py)
  <br>Guards · `UseAppAuth` → `RequireOrganizationAccess`
  <br>SQL · Both check_results, synthetic_checks
- [x] `GET /api/organizations/:organizationId/incidents` · `IncidentController.List` → [src/monitor/status.rs](src/monitor/status.rs) · 200 [objects.py](tests/objects.py) [status_pages.py](tests/status_pages.py)
  <br>Guards · `UseAppAuth` → `RequireOrganizationAccess` → `Transactional`
  <br>SQL · Both check_incidents, incident_updates, post_mortems, status_pages, synthetic_checks
- [x] `GET /api/organizations/:organizationId/incidents/:incidentId/updates` · `IncidentController.ListUpdates` → [src/monitor/status.rs](src/monitor/status.rs) · 200 [objects.py](tests/objects.py) [status_pages.py](tests/status_pages.py)
  <br>Guards · `UseAppAuth` → `RequireOrganizationAccess` → `Transactional`
  <br>SQL · Both check_incidents, incident_updates, status_pages, synthetic_checks
- [x] `GET /api/organizations/:organizationId/status-pages/:id/incidents` · `IncidentController.ListForStatusPage` → [src/monitor/status.rs](src/monitor/status.rs) · 200 [objects.py](tests/objects.py) [status_pages.py](tests/status_pages.py)
  <br>Guards · `UseAppAuth` → `RequireOrganizationAccess` → `Transactional`
  <br>SQL · Both check_incidents, incident_updates, post_mortems, status_pages, synthetic_checks
- [x] `POST /api/organizations/:organizationId/status-pages/:id/incidents` · `IncidentController.Create` → [src/monitor/status.rs](src/monitor/status.rs) · 201 [checks_monitors.py](tests/checks_monitors.py) [objects.py](tests/objects.py) [status_pages.py](tests/status_pages.py)
  <br>Guards · `UseAppAuth` → `RequireAdminAccess` → `Transactional`
  <br>SQL · Both check_incidents, incident_updates, status_pages · Rust only synthetic_checks
- [x] `PUT /api/organizations/:organizationId/incidents/:incidentId` · `IncidentController.Update` → [src/monitor/status.rs](src/monitor/status.rs) · 200 [checks_monitors.py](tests/checks_monitors.py) [objects.py](tests/objects.py) [status_pages.py](tests/status_pages.py)
  <br>Guards · `UseAppAuth` → `RequireAdminAccess` → `Transactional`
  <br>SQL · Both check_incidents, status_pages, synthetic_checks
- [x] `DELETE /api/organizations/:organizationId/incidents/:incidentId` · `IncidentController.Delete` → [src/monitor/status.rs](src/monitor/status.rs) · 200 [checks_monitors.py](tests/checks_monitors.py) [objects.py](tests/objects.py) [status_pages.py](tests/status_pages.py)
  <br>Guards · `UseAppAuth` → `RequireAdminAccess` → `Transactional`
  <br>SQL · Both check_incidents, status_pages, synthetic_checks
- [x] `POST /api/organizations/:organizationId/incidents/:incidentId/updates` · `IncidentController.CreateUpdate` → [src/monitor/status.rs](src/monitor/status.rs) · 201 [checks_monitors.py](tests/checks_monitors.py) [objects.py](tests/objects.py) [status_pages.py](tests/status_pages.py)
  <br>Guards · `UseAppAuth` → `RequireAdminAccess` → `Transactional`
  <br>SQL · Both check_incidents, incident_updates, status_pages, synthetic_checks
- [x] `DELETE /api/organizations/:organizationId/incidents/:incidentId/updates/:updateId` · `IncidentController.DeleteUpdate` → [src/monitor/status.rs](src/monitor/status.rs) · 200 [checks_monitors.py](tests/checks_monitors.py) [objects.py](tests/objects.py) [status_pages.py](tests/status_pages.py)
  <br>Guards · `UseAppAuth` → `RequireAdminAccess` → `Transactional`
  <br>SQL · Both check_incidents, incident_updates, status_pages, synthetic_checks
- [x] `GET /api/post-mortems` · `PostMortemController.List` → [src/documents.rs](src/documents.rs) · 200 [documents.py](tests/documents.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `Transactional`
  <br>SQL · Both post_mortems
- [x] `GET /api/post-mortems/:id` · `PostMortemController.Get` → [src/documents.rs](src/documents.rs) · 200 [documents.py](tests/documents.py) [mcp_writes.py](tests/mcp_writes.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `Transactional`
  <br>SQL · Both post_mortems
- [x] `GET /api/post-mortems/:id/activity` · `PostMortemController.Activity` → [src/documents.rs](src/documents.rs) · 200 [documents.py](tests/documents.py) [checks_monitors.py](tests/checks_monitors.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `Transactional`
  <br>SQL · Both post_mortem_events, post_mortems
- [x] `POST /api/post-mortems` · `PostMortemController.Create` → [src/documents.rs](src/documents.rs) · 201 [documents.py](tests/documents.py) [checks_monitors.py](tests/checks_monitors.py) [cli_tables.py](tests/cli_tables.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `RequireWriteAccess` → `Transactional`
  <br>SQL · Both check_incidents, post_mortem_events, post_mortems, status_pages, synthetic_checks
- [x] `PUT /api/post-mortems/:id` · `PostMortemController.Update` → [src/documents.rs](src/documents.rs) · 200 [documents.py](tests/documents.py) [checks_monitors.py](tests/checks_monitors.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `RequireWriteAccess` → `Transactional`
  <br>SQL · Both check_incidents, post_mortem_events, post_mortems, status_pages, synthetic_checks
- [x] `DELETE /api/post-mortems/:id` · `PostMortemController.Delete` → [src/documents.rs](src/documents.rs) · 200 [documents.py](tests/documents.py) [checks_monitors.py](tests/checks_monitors.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `RequireWriteAccess` → `Transactional`
  <br>SQL · Both post_mortems
- [x] `GET /api/sdk-config/rules` · `SdkConfigController.ListRules` → [src/sdk/mod.rs](src/sdk/mod.rs) · 200 [checks_sdk_setup.py](tests/checks_sdk_setup.py) [mcp_writes.py](tests/mcp_writes.py) [sdk.py](tests/sdk.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `Transactional`
  <br>SQL · Both sdk_config_rules
- [x] `POST /api/sdk-config/rules` · `SdkConfigController.CreateRule` → [src/sdk/mod.rs](src/sdk/mod.rs) · 201 [checks_sdk_setup.py](tests/checks_sdk_setup.py) [parity_ingest.py](tests/parity_ingest.py) [progress.py](tests/progress.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `RequireWriteAccess` → `Transactional`
  <br>SQL · Both sdk_config_rules
- [x] `PUT /api/sdk-config/rules/reorder` · `SdkConfigController.ReorderRules` → [src/sdk/mod.rs](src/sdk/mod.rs) · 200 [sdk.py](tests/sdk.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `RequireWriteAccess` → `Transactional`
  <br>SQL · Both sdk_config_rules
- [x] `PUT /api/sdk-config/rules/:id` · `SdkConfigController.UpdateRule` → [src/sdk/mod.rs](src/sdk/mod.rs) · 200 [checks_sdk_setup.py](tests/checks_sdk_setup.py) [sdk.py](tests/sdk.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `RequireWriteAccess` → `Transactional`
  <br>SQL · Both sdk_config_rules
- [x] `DELETE /api/sdk-config/rules/:id` · `SdkConfigController.DeleteRule` → [src/sdk/mod.rs](src/sdk/mod.rs) · 200 [checks_sdk_setup.py](tests/checks_sdk_setup.py) [sdk.py](tests/sdk.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `RequireWriteAccess` → `Transactional`
  <br>SQL · Both sdk_config_rules
- [x] `GET /api/saved-filters` · `SavedFilterController.List` → [src/filters.rs](src/filters.rs) · 200 [contract.py](tests/contract.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `Transactional`
  <br>SQL · Both saved_filters
- [x] `POST /api/saved-filters` · `SavedFilterController.Create` → [src/filters.rs](src/filters.rs) · 201 [checks_alerting.py](tests/checks_alerting.py) [contract.py](tests/contract.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `RequireWriteAccess` → `Transactional`
  <br>SQL · Both saved_filters
- [x] `PUT /api/saved-filters/:id` · `SavedFilterController.Update` → [src/filters.rs](src/filters.rs) · 200 [checks_alerting.py](tests/checks_alerting.py) [contract.py](tests/contract.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `RequireWriteAccess` → `Transactional`
  <br>SQL · Both saved_filters
- [x] `DELETE /api/saved-filters/:id` · `SavedFilterController.Delete` → [src/filters.rs](src/filters.rs) · 200 [checks_alerting.py](tests/checks_alerting.py) [contract.py](tests/contract.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `RequireWriteAccess` → `Transactional`
  <br>SQL · Both saved_filters
- [x] `POST /api/sdk-config/preview` · `SdkConfigController.Preview` → [src/sdk/mod.rs](src/sdk/mod.rs) · 200 [checks_sdk_setup.py](tests/checks_sdk_setup.py) [parity_ingest.py](tests/parity_ingest.py) [sdk.py](tests/sdk.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `Transactional`
  <br>SQL · Both sdk_captures, sdk_config_rules
- [x] `GET /api/sdk-config/captures` · `SdkConfigController.ListCaptures` → [src/sdk/mod.rs](src/sdk/mod.rs) · 200 [progress.py](tests/progress.py) [sdk.py](tests/sdk.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `Transactional`
  <br>SQL · Both sdk_captures
- [x] `POST /api/sdk-config/captures` · `SdkConfigController.CreateCapture` → [src/sdk/mod.rs](src/sdk/mod.rs) · 201 [checks_sdk_setup.py](tests/checks_sdk_setup.py) [progress.py](tests/progress.py) [sdk.py](tests/sdk.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `RequireWriteAccess` → `Transactional`
  <br>SQL · Both sdk_captures
- [x] `DELETE /api/sdk-config/captures/:id` · `SdkConfigController.CancelCapture` → [src/sdk/mod.rs](src/sdk/mod.rs) · 200 [checks_sdk_setup.py](tests/checks_sdk_setup.py) [sdk.py](tests/sdk.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `RequireWriteAccess` → `Transactional`
  <br>SQL · Both sdk_captures
- [x] `GET /api/status/:slug` · `StatusPageController.Public` → [src/monitor/status.rs](src/monitor/status.rs) · 200 [objects.py](tests/objects.py) [status_pages.py](tests/status_pages.py)
  <br>Guards · `RateLimitPerIP(30, time.Minute)`
  <br>SQL · Both check_incidents, check_results, incident_updates, status_pages, synthetic_checks · Rust only post_mortems
- [x] `GET /api/status/:slug/logo` · `StatusPageController.PublicLogo` → [src/monitor/status.rs](src/monitor/status.rs) · 200 [objects.py](tests/objects.py) [status_pages.py](tests/status_pages.py)
  <br>Guards · `RateLimitPerIP(60, time.Minute)`
  <br>SQL · Both status_pages
- [x] `GET /api/organizations/:organizationId/teams` · `TeamController.List` → [src/monitor/paging/mod.rs](src/monitor/paging/mod.rs) · 200 [checks_oncall.py](tests/checks_oncall.py) [paging.py](tests/paging.py)
  <br>Guards · `UseAppAuth` → `RequireOrganizationAccess` → `Transactional`
  <br>SQL · Both oncall_schedules, project_teams, team_members, teams
- [x] `POST /api/organizations/:organizationId/teams` · `TeamController.Create` → [src/monitor/paging/mod.rs](src/monitor/paging/mod.rs) · 201 [checks_oncall.py](tests/checks_oncall.py) [mcp_reads.py](tests/mcp_reads.py) [paging.py](tests/paging.py)
  <br>Guards · `UseAppAuth` → `RequireAdminAccess` → `Transactional`
  <br>SQL · Both project_teams, team_members, teams · Rust only oncall_schedules
- [x] `PUT /api/organizations/:organizationId/teams/:teamId` · `TeamController.Update` → [src/monitor/paging/mod.rs](src/monitor/paging/mod.rs) · 200 [checks_oncall.py](tests/checks_oncall.py) [paging.py](tests/paging.py)
  <br>Guards · `UseAppAuth` → `RequireAdminAccess` → `Transactional`
  <br>SQL · Both teams · Rust only oncall_schedules, project_teams, team_members
- [x] `DELETE /api/organizations/:organizationId/teams/:teamId` · `TeamController.Delete` → [src/monitor/paging/mod.rs](src/monitor/paging/mod.rs) · 200 [checks_oncall.py](tests/checks_oncall.py) [paging.py](tests/paging.py)
  <br>Guards · `UseAppAuth` → `RequireAdminAccess` → `Transactional`
  <br>SQL · Both escalation_policies, oncall_schedules, teams
- [x] `PUT /api/organizations/:organizationId/teams/:teamId/members` · `TeamController.SetMembers` → [src/monitor/paging/mod.rs](src/monitor/paging/mod.rs) · 200 [checks_oncall.py](tests/checks_oncall.py) [paging.py](tests/paging.py)
  <br>Guards · `UseAppAuth` → `RequireAdminAccess` → `Transactional`
  <br>SQL · Both team_members, teams
- [x] `PUT /api/organizations/:organizationId/teams/:teamId/projects` · `TeamController.SetProjects` → [src/monitor/paging/mod.rs](src/monitor/paging/mod.rs) · 200 [checks_oncall.py](tests/checks_oncall.py) [paging.py](tests/paging.py)
  <br>Guards · `UseAppAuth` → `RequireAdminAccess` → `Transactional`
  <br>SQL · Both project_teams, teams
- [x] `GET /api/organizations/:organizationId/schedules` · `OncallController.ListSchedules` → [src/monitor/paging/schedules.rs](src/monitor/paging/schedules.rs) · 200 [checks_oncall.py](tests/checks_oncall.py) [paging.py](tests/paging.py)
  <br>Guards · `UseAppAuth` → `RequireOrganizationAccess` → `Transactional`
  <br>SQL · Both oncall_schedules
- [x] `POST /api/organizations/:organizationId/schedules` · `OncallController.CreateSchedule` → [src/monitor/paging/schedules.rs](src/monitor/paging/schedules.rs) · 201 [checks_oncall.py](tests/checks_oncall.py) [mcp_reads.py](tests/mcp_reads.py) [paging.py](tests/paging.py)
  <br>Guards · `UseAppAuth` → `RequireAdminAccess` → `Transactional`
  <br>SQL · Both oncall_schedules, teams
- [x] `GET /api/organizations/:organizationId/schedules/:scheduleId` · `OncallController.GetSchedule` → [src/monitor/paging/schedules.rs](src/monitor/paging/schedules.rs) · 200 [checks_oncall.py](tests/checks_oncall.py) [paging.py](tests/paging.py)
  <br>Guards · `UseAppAuth` → `RequireOrganizationAccess` → `Transactional`
  <br>SQL · Both oncall_overrides, oncall_schedules
- [x] `PUT /api/organizations/:organizationId/schedules/:scheduleId` · `OncallController.UpdateSchedule` → [src/monitor/paging/schedules.rs](src/monitor/paging/schedules.rs) · 200 [checks_oncall.py](tests/checks_oncall.py) [paging.py](tests/paging.py)
  <br>Guards · `UseAppAuth` → `RequireAdminAccess` → `Transactional`
  <br>SQL · Both oncall_schedules, teams
- [x] `DELETE /api/organizations/:organizationId/schedules/:scheduleId` · `OncallController.DeleteSchedule` → [src/monitor/paging/schedules.rs](src/monitor/paging/schedules.rs) · 200 [checks_oncall.py](tests/checks_oncall.py) [paging.py](tests/paging.py)
  <br>Guards · `UseAppAuth` → `RequireAdminAccess` → `Transactional`
  <br>SQL · Both escalation_policies, oncall_schedules
- [x] `GET /api/organizations/:organizationId/schedules/:scheduleId/timeline` · `OncallController.Timeline` → [src/monitor/paging/schedules.rs](src/monitor/paging/schedules.rs) · 200 [checks_oncall.py](tests/checks_oncall.py) [paging.py](tests/paging.py)
  <br>Guards · `UseAppAuth` → `RequireOrganizationAccess` → `Transactional`
  <br>SQL · Both oncall_overrides, oncall_schedules
- [x] `POST /api/organizations/:organizationId/schedules/:scheduleId/overrides` · `OncallController.CreateOverride` → [src/monitor/paging/schedules.rs](src/monitor/paging/schedules.rs) · 201 [checks_oncall.py](tests/checks_oncall.py) [paging.py](tests/paging.py)
  <br>Guards · `UseAppAuth` → `RequireOrganizationAccess` → `Transactional`
  <br>SQL · Both oncall_overrides, oncall_schedules
- [x] `DELETE /api/organizations/:organizationId/schedules/:scheduleId/overrides/:overrideId` · `OncallController.DeleteOverride` → [src/monitor/paging/schedules.rs](src/monitor/paging/schedules.rs) · 200 [checks_oncall.py](tests/checks_oncall.py) [paging.py](tests/paging.py)
  <br>Guards · `UseAppAuth` → `RequireOrganizationAccess` → `Transactional`
  <br>SQL · Both oncall_overrides, oncall_schedules
- [x] `GET /api/organizations/:organizationId/oncall/now` · `OncallController.Now` → [src/monitor/paging/mod.rs](src/monitor/paging/mod.rs) · 200 [paging.py](tests/paging.py)
  <br>Guards · `UseAppAuth` → `RequireOrganizationAccess` → `Transactional`
  <br>SQL · Both oncall_overrides, oncall_schedules, project_teams, team_members, teams
- [x] `GET /api/oncall/current` · `OncallController.Current` → [src/monitor/paging/mod.rs](src/monitor/paging/mod.rs) · 200 [paging.py](tests/paging.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `Transactional`
  <br>SQL · Both oncall_overrides, oncall_schedules, project_teams, teams · Rust only team_members
- [x] `GET /api/escalation-policies` · `EscalationPolicyController.ListForProject` → [src/monitor/paging/mod.rs](src/monitor/paging/mod.rs) · 200 [paging.py](tests/paging.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `Transactional`
  <br>SQL · Both escalation_policies
- [x] `GET /api/organizations/:organizationId/escalation-policies` · `EscalationPolicyController.ListForOrganization` → [src/monitor/paging/mod.rs](src/monitor/paging/mod.rs) · 200 [checks_oncall.py](tests/checks_oncall.py) [paging.py](tests/paging.py)
  <br>Guards · `UseAppAuth` → `RequireOrganizationAccess` → `Transactional`
  <br>SQL · Both escalation_policies
- [x] `POST /api/organizations/:organizationId/escalation-policies` · `EscalationPolicyController.Create` → [src/monitor/paging/mod.rs](src/monitor/paging/mod.rs) · 201 [channels.py](tests/channels.py) [checks_alerting.py](tests/checks_alerting.py) [checks_oncall.py](tests/checks_oncall.py)
  <br>Guards · `UseAppAuth` → `RequireAdminAccess` → `Transactional`
  <br>SQL · Both escalation_policies, notification_channels, oncall_schedules, teams
- [x] `PUT /api/organizations/:organizationId/escalation-policies/:id` · `EscalationPolicyController.Update` → [src/monitor/paging/mod.rs](src/monitor/paging/mod.rs) · 200 [checks_oncall.py](tests/checks_oncall.py) [paging.py](tests/paging.py)
  <br>Guards · `UseAppAuth` → `RequireAdminAccess` → `Transactional`
  <br>SQL · Both escalation_policies, oncall_schedules
- [x] `DELETE /api/organizations/:organizationId/escalation-policies/:id` · `EscalationPolicyController.Delete` → [src/monitor/paging/mod.rs](src/monitor/paging/mod.rs) · 200 [checks_oncall.py](tests/checks_oncall.py) [paging.py](tests/paging.py)
  <br>Guards · `UseAppAuth` → `RequireAdminAccess` → `Transactional`
  <br>SQL · Both escalation_policies, notification_channels
- [x] `POST /api/pages` · `PageController.List` → [src/monitor/paging/pages.rs](src/monitor/paging/pages.rs) · 200 [checks_oncall.py](tests/checks_oncall.py) [paging.py](tests/paging.py) [runner.py](tests/runner.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `Transactional`
  <br>SQL · Both pages
- [x] `POST /api/pages/for-issues` · `PageController.UnresolvedForIssues` → [src/monitor/paging/pages.rs](src/monitor/paging/pages.rs) · 200 [checks_oncall.py](tests/checks_oncall.py) [paging.py](tests/paging.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `Transactional`
  <br>SQL · Both pages
- [x] `POST /api/pages/bulk-acknowledge` · `PageController.BulkAcknowledge` → [src/monitor/paging/pages.rs](src/monitor/paging/pages.rs) · 200 [checks_oncall.py](tests/checks_oncall.py) [paging.py](tests/paging.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `Transactional`
  <br>SQL · Both notification_outbox, pages · Rust only page_notifications
- [x] `POST /api/pages/bulk-resolve` · `PageController.BulkResolve` → [src/monitor/paging/pages.rs](src/monitor/paging/pages.rs) · 200 [checks_oncall.py](tests/checks_oncall.py) [paging.py](tests/paging.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `Transactional`
  <br>SQL · Both archived_exceptions, notification_outbox, pages · Rust only page_notifications
- [x] `GET /api/pages/open-count` · `PageController.OpenCount` → [src/monitor/paging/pages.rs](src/monitor/paging/pages.rs) · 200 [channels.py](tests/channels.py) [checks_oncall.py](tests/checks_oncall.py) [mcp_writes.py](tests/mcp_writes.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `Transactional`
  <br>SQL · Both pages
- [x] `GET /api/pages/:id` · `PageController.Get` → [src/monitor/paging/pages.rs](src/monitor/paging/pages.rs) · 200 [channels.py](tests/channels.py) [checks_oncall.py](tests/checks_oncall.py) [paging.py](tests/paging.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `Transactional`
  <br>SQL · Both page_notifications, pages
- [x] `POST /api/pages/:id/acknowledge` · `PageController.Acknowledge` → [src/monitor/paging/pages.rs](src/monitor/paging/pages.rs) · 200 [cancellation.py](tests/cancellation.py) [checks_oncall.py](tests/checks_oncall.py) [paging.py](tests/paging.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `Transactional`
  <br>SQL · Both notification_outbox, page_notifications, pages
- [x] `POST /api/pages/:id/resolve` · `PageController.Resolve` → [src/monitor/paging/pages.rs](src/monitor/paging/pages.rs) · 200 [channels.py](tests/channels.py) [checks_oncall.py](tests/checks_oncall.py) [paging.py](tests/paging.py)
  <br>Guards · `UseAppAuth` → `RequireProjectAccess` → `Transactional`
  <br>SQL · Both archived_exceptions, notification_outbox, pages · Rust only page_notifications
- [x] `GET /api/contact-methods` · `ContactMethodController.List` → [src/monitor/paging/contacts.rs](src/monitor/paging/contacts.rs) · 200 [checks_oncall.py](tests/checks_oncall.py) [paging.py](tests/paging.py) [sms.py](tests/sms.py)
  <br>Guards · `UseAppAuth` → `Transactional`
  <br>SQL · Both user_contact_methods
- [x] `POST /api/contact-methods` · `ContactMethodController.Create` → [src/monitor/paging/contacts.rs](src/monitor/paging/contacts.rs) · 201 [channels.py](tests/channels.py) [checks_oncall.py](tests/checks_oncall.py) [mcp_writes.py](tests/mcp_writes.py)
  <br>Guards · `UseAppAuth` → `RateLimitPerUser(20, 10*time.Minute)` → `Transactional`
  <br>SQL · Both notification_outbox, user_contact_methods
- [x] `PUT /api/contact-methods/:id` · `ContactMethodController.Update` → [src/monitor/paging/contacts.rs](src/monitor/paging/contacts.rs) · 200 [paging.py](tests/paging.py) [parity_notify.py](tests/parity_notify.py) [sms.py](tests/sms.py)
  <br>Guards · `UseAppAuth` → `RateLimitPerUser(30, 10*time.Minute)` → `Transactional`
  <br>SQL · Both notification_outbox, user_contact_methods
- [x] `DELETE /api/contact-methods/:id` · `ContactMethodController.Delete` → [src/monitor/paging/contacts.rs](src/monitor/paging/contacts.rs) · 200 [checks_oncall.py](tests/checks_oncall.py) [paging.py](tests/paging.py) [sms.py](tests/sms.py)
  <br>Guards · `UseAppAuth` → `Transactional`
  <br>SQL · Both user_contact_methods · Rust only notification_outbox
- [x] `POST /api/contact-methods/:id/test` · `ContactMethodController.Test` → [src/monitor/paging/contacts.rs](src/monitor/paging/contacts.rs) · 200 [paging.py](tests/paging.py)
  <br>Guards · `UseAppAuth` → `RateLimitPerUser(10, 10*time.Minute)`
  <br>SQL · Both user_contact_methods
- [x] `POST /api/contact-methods/:id/verify` · `ContactMethodController.Verify` → [src/monitor/paging/contacts.rs](src/monitor/paging/contacts.rs) · 200 [sms.py](tests/sms.py)
  <br>Guards · `UseAppAuth` → `RateLimitPerUser(10, time.Minute)`
  <br>SQL · Both notification_outbox, user_contact_methods
- [x] `POST /api/contact-methods/:id/resend-code` · `ContactMethodController.ResendCode` → [src/monitor/paging/contacts.rs](src/monitor/paging/contacts.rs) · 200 [sms.py](tests/sms.py)
  <br>Guards · `UseAppAuth` → `RateLimitPerUser(3, 5*time.Minute)` → `Transactional`
  <br>SQL · Both notification_outbox, user_contact_methods
- [x] `GET /api/user-notification-rules` · `UserNotificationRuleController.Get` → [src/monitor/paging/contacts.rs](src/monitor/paging/contacts.rs) · 200 [checks_oncall.py](tests/checks_oncall.py) [paging.py](tests/paging.py)
  <br>Guards · `UseAppAuth` → `Transactional`
  <br>SQL · Both user_notification_rules · Rust only user_contact_methods
- [x] `PUT /api/user-notification-rules` · `UserNotificationRuleController.Put` → [src/monitor/paging/contacts.rs](src/monitor/paging/contacts.rs) · 200 [channels.py](tests/channels.py) [checks_oncall.py](tests/checks_oncall.py) [paging.py](tests/paging.py)
  <br>Guards · `UseAppAuth` → `Transactional`
  <br>SQL · Both user_contact_methods, user_notification_rules
- [x] `GET /api/ack/:token` · `AckController.Get` → [src/monitor/paging/pages.rs](src/monitor/paging/pages.rs) · 200 [channels.py](tests/channels.py)
  <br>Guards · `RateLimitPerIP(30, time.Minute)` → `Transactional`
  <br>SQL · Both page_notifications, pages
- [x] `POST /api/ack/:token` · `AckController.Acknowledge` → [src/monitor/paging/pages.rs](src/monitor/paging/pages.rs) · 200 [channels.py](tests/channels.py)
  <br>Guards · `RateLimitPerIP(10, time.Minute)` → `Transactional`
  <br>SQL · Both notification_outbox, page_notifications, pages

## Origin and fallback

- [x] `GET /health` · `cmd/run.go` → [src/main.rs](src/main.rs) · 200 [origin.py](tests/origin.py)
- [x] `GET /version` · `cmd/run.go` → [src/main.rs](src/main.rs) · 200 [origin.py](tests/origin.py)
- [x] `GET /.well-known/oauth-authorization-server` · `WellKnownController` → [src/mcp.rs](src/mcp.rs) · 200 [origin.py](tests/origin.py)
  <br>Guards · `WellKnownCors`
- [x] `OPTIONS /.well-known/oauth-authorization-server` · `WellKnownCors` → [src/routes.rs](src/routes.rs) · 204 [origin.py](tests/origin.py)
- [x] `GET /.well-known/oauth-protected-resource` · `WellKnownController` → [src/mcp.rs](src/mcp.rs) · 200 [origin.py](tests/origin.py)
  <br>Guards · `WellKnownCors`
- [x] `OPTIONS /.well-known/oauth-protected-resource` · `WellKnownCors` → [src/routes.rs](src/routes.rs) · 204 [origin.py](tests/origin.py)
- [x] `GET /.well-known/oauth-protected-resource/mcp` · `WellKnownController` → [src/mcp.rs](src/mcp.rs) · 200 [origin.py](tests/origin.py)
  <br>Guards · `WellKnownCors`
- [x] `OPTIONS /.well-known/oauth-protected-resource/mcp` · `WellKnownCors` → [src/routes.rs](src/routes.rs) · 204 [origin.py](tests/origin.py)
- [x] `GET /.well-known/oauth-protected-resource/mcp/write` · `WellKnownController` → [src/mcp.rs](src/mcp.rs) · 200 [origin.py](tests/origin.py)
  <br>Guards · `WellKnownCors`
- [x] `OPTIONS /.well-known/oauth-protected-resource/mcp/write` · `WellKnownCors` → [src/routes.rs](src/routes.rs) · 204 [origin.py](tests/origin.py)
- [x] `GET /mcp` · `mcpmount.GinHandler` → [src/mcp.rs](src/mcp.rs) · 200 [origin.py](tests/origin.py)
  <br>Guards · `MCPCors`
- [x] `POST /mcp` · `mcpmount.GinHandler` → [src/mcp.rs](src/mcp.rs) · 200 [origin.py](tests/origin.py)
  <br>Guards · `MCPCors`
- [x] `DELETE /mcp` · `mcpmount.GinHandler` → [src/mcp.rs](src/mcp.rs) · 204 [origin.py](tests/origin.py)
  <br>Guards · `MCPCors`
- [x] `OPTIONS /mcp` · `MCPCors` → [src/routes.rs](src/routes.rs) · 204 [origin.py](tests/origin.py)
- [x] `GET /mcp/` · `mcpmount.GinHandler` → [src/mcp.rs](src/mcp.rs) · 200 [origin.py](tests/origin.py)
  <br>Guards · `MCPCors`
- [x] `POST /mcp/` · `mcpmount.GinHandler` → [src/mcp.rs](src/mcp.rs) · 200 [origin.py](tests/origin.py)
  <br>Guards · `MCPCors`
- [x] `DELETE /mcp/` · `mcpmount.GinHandler` → [src/mcp.rs](src/mcp.rs) · 204 [origin.py](tests/origin.py)
  <br>Guards · `MCPCors`
- [x] `OPTIONS /mcp/` · `MCPCors` → [src/routes.rs](src/routes.rs) · 204 [origin.py](tests/origin.py)
- [x] `GET /mcp/write` · `mcpmount.GinHandler` → [src/mcp.rs](src/mcp.rs) · 200 [origin.py](tests/origin.py)
  <br>Guards · `MCPCors`
- [x] `POST /mcp/write` · `mcpmount.GinHandler` → [src/mcp.rs](src/mcp.rs) · 200 [origin.py](tests/origin.py)
  <br>Guards · `MCPCors`
- [x] `DELETE /mcp/write` · `mcpmount.GinHandler` → [src/mcp.rs](src/mcp.rs) · 204 [origin.py](tests/origin.py)
  <br>Guards · `MCPCors`
- [x] `OPTIONS /mcp/write` · `MCPCors` → [src/routes.rs](src/routes.rs) · 204 [origin.py](tests/origin.py)
- [x] `GET /mcp/write/` · `mcpmount.GinHandler` → [src/mcp.rs](src/mcp.rs) · 200 [origin.py](tests/origin.py)
  <br>Guards · `MCPCors`
- [x] `POST /mcp/write/` · `mcpmount.GinHandler` → [src/mcp.rs](src/mcp.rs) · 200 [origin.py](tests/origin.py)
  <br>Guards · `MCPCors`
- [x] `DELETE /mcp/write/` · `mcpmount.GinHandler` → [src/mcp.rs](src/mcp.rs) · 204 [origin.py](tests/origin.py)
  <br>Guards · `MCPCors`
- [x] `OPTIONS /mcp/write/` · `MCPCors` → [src/routes.rs](src/routes.rs) · 204 [origin.py](tests/origin.py)
- [x] `GET /assets/*filepath` · `cmd/run.go` → [src/frontend.rs](src/frontend.rs) · 200 [origin.py](tests/origin.py)
- [x] `HEAD /assets/*filepath` · `cmd/run.go` → [src/frontend.rs](src/frontend.rs) · 200 [origin.py](tests/origin.py)
- [x] `GET /_app/*filepath` · `cmd/run.go` → [src/frontend.rs](src/frontend.rs) · 200 [origin.py](tests/origin.py)
- [x] `HEAD /_app/*filepath` · `cmd/run.go` → [src/frontend.rs](src/frontend.rs) · 200 [origin.py](tests/origin.py)
- [x] `GET /favicon.ico` · `cmd/run.go` → [src/frontend.rs](src/frontend.rs) · 200 [origin.py](tests/origin.py)
- [x] `GET /robots.txt` · `cmd/run.go` → [src/frontend.rs](src/frontend.rs) · 200 [origin.py](tests/origin.py)
- [x] `* NoRoute` · `createSPAHandler / API_ONLY` → [src/frontend.rs](src/frontend.rs) · 404 [origin.py](tests/origin.py)
