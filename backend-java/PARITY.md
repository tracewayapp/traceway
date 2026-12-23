# Parity with the Go backend

One row per Go controller file (`backend/app/controllers/**`), per middleware file and per subsystem or worker that `backend/cmd/run.go` starts. Status: **done**, **partial**, **todo**. Domain is the Java package and `*Module` that owns it (CONVENTIONS.md). Update the row in the same commit as the port.

Every route of `routes.go` is registered with its exact middleware chain, so authentication and access checks already behave (`middleware.py` passes). A `todo` handler answers 501 `{"error":"not implemented in the Java server yet: <Go handler>"}`.

## Controllers

| Go file | Domain | Status | Notes |
|---|---|---|---|
| `ack.controller.go` | oncall | done | oncall.AckController |
| `agent_connection.controller.go` | agentauth | done | agentauth.AgentConnectionController |
| `ai_trace.controller.go` | telemetry | done | AiTraceController; reads in read.AiReads, AiConversations; telemetry reads on SQLite only, DuckDB and ClickHouse missing |
| `auth.controller.go` | accounts | done | AuthController (login, scoped login, register, login bundle, has-organizations) |
| `chart.go` | telemetry | done | read.Charts, ChartBinning, SqliteCharts; telemetry reads on SQLite only, DuckDB and ClickHouse missing |
| `clientcontrollers/app_issue_fingerprint.go` | ingest | done | ingest.hash.ExceptionHash |
| `clientcontrollers/client.controller.go` | ingest | done | ingest.report (ReportHandler, ReportConverter) |
| `clientcontrollers/log_throttle.go` | ingest | done | ingest.report.MessageThrottle, ingest.ClientLogLimiter |
| `clientcontrollers/profile_ingest.controller.go` | profiling | done | ProfileIngestController; pprof decoding in profiling.pprof, OTLP profiles in OtlpProfileDecoder |
| `clientcontrollers/recordings.controller.go` | ingest | done | ingest.recordings.RecordingsHandler |
| `contact_method.controller.go` | oncall | done | oncall.ContactMethodController |
| `dashboard.controller.go` | telemetry | done | HomeController, HomeMetrics, SetupGuide |
| `dashboard_embed.controller.go` | dashboards | done | EmbedController, EmbedLink (tokens in Go's format), EmbedWidgets |
| `dashboard_io.controller.go` | dashboards | partial | TransferController, dashboards/grafana; needs LogQuery and WidgetQueries (java/engines) for query sources |
| `dashboard_template.controller.go` | dashboards | done | TemplateController, TemplateInstaller |
| `dashboard_widgets.controller.go` | dashboards | partial | WidgetController, StarController; saving a promql, logql or traceql source needs WidgetQueries (java/engines) |
| `dashboards.controller.go` | dashboards | partial | DashboardController; saving a promql, logql or traceql source needs WidgetQueries (java/engines) |
| `device_auth.controller.go` | agentauth | done | agentauth.DeviceAuthController; services/authserver is DeviceFlow, RefreshFlow and AuthorizationFlow |
| `distributed_trace.controller.go` | telemetry | done | DistributedTraceController, DistributedTrace, SpanParents; telemetry reads on SQLite only, DuckDB and ClickHouse missing |
| `email_preview.controller.go` | alerting | done | alerting.EmailPreviewController |
| `endpoint.controller.go` | telemetry | done | EndpointController; read.EndpointReads; telemetry reads on SQLite only, DuckDB and ClickHouse missing |
| `endpoint_detail.controller.go` | telemetry | done | EndpointController.detail, OccurrenceErrors |
| `escalation_policy.controller.go` | oncall | done | oncall.EscalationPolicyController |
| `exception_stack_trace.controller.go` | telemetry | done | IssueController, Recordings; read.ExceptionReads, ExceptionRecording; telemetry reads on SQLite only, DuckDB and ClickHouse missing |
| `health_deep.go` | ops | done | ops.health.HealthDeepController |
| `health_deep_ch.go` | ops | done | ops.health.ClickHouseHealth (over HTTP) |
| `health_deep_stub.go` | ops | done | the same controller: chReachable is false without ClickHouse |
| `incident.controller.go` | monitors | done | monitors.api.IncidentController |
| `instance_url.go` | projects | done | InstanceUrl |
| `invitation.controller.go` | accounts | done | InvitationController |
| `limits.go` | projects | done | ProjectHooks.Limit, AccountHooks.memberLimit / organizationLimit (cloud only; none registered) |
| `log.controller.go` | telemetry | done | LogController; read.LogReads, LogSearch, LogHistogram; telemetry reads on SQLite only, DuckDB and ClickHouse missing |
| `loki_api.controller.go` | queries | todo | routes registered, handler is Stub.todo |
| `member.controller.go` | accounts | done | OrganizationController (members); schedule cleanup on removal is an AccountHooks.MEMBER_REMOVED hook the oncall domain registers |
| `metric_logql.go` | queries | partial | called from metrics/MetricQueries; needs WidgetQueries (java/engines) |
| `metric_promql.go` | queries | partial | called from metrics/MetricQueries; needs WidgetQueries (java/engines) |
| `metric_query.controller.go` | queries | done | metrics/MetricQueryController, MetricDiscoveryController, MetricQueries |
| `metric_record.controller.go` | telemetry | done | HomeController.stats |
| `metric_traceql.go` | queries | partial | called from metrics/MetricQueries; needs WidgetQueries (java/engines) |
| `metrics.controller.go` | queries | done | metrics/MetricsController |
| `multipart_upload.go` | symbolication.upload | done | UploadForm on http.multipart; a boundary in RFC 2231 continuations is not read |
| `notification_channel.controller.go` | alerting | done | alerting.NotificationChannelController, one *Adapter per channel type |
| `notification_history.controller.go` | alerting | partial | alerting.NotificationHistoryController; FiredNotificationRepository has only its SQLite version, DuckDB and ClickHouse are missing |
| `notification_rule.controller.go` | alerting | done | alerting.NotificationRuleController |
| `oauth.controller.go` | agentauth | done | agentauth.sso.SsoController; the login session is sealed with AES-GCM instead of gorilla/securecookie, so a login under way does not survive a switch between the servers |
| `oauth_authorize.controller.go` | agentauth | done | agentauth.OauthAuthorizeController |
| `oncall.controller.go` | oncall | done | oncall.OncallController, ScheduleResolver |
| `opampcontrollers/opamp.controller.go` | sdkconfig.opamp | done | OpampController, with the capture progress stages in CaptureProgressRecorder |
| `organization.controller.go` | accounts | done | OrganizationController |
| `organization_overview.controller.go` | monitors | done | telemetry.overview: OrganizationOverviewController, Servers, Issues; telemetry reads on SQLite only, DuckDB and ClickHouse missing |
| `otel_span.controller.go` | telemetry | done | SpanController.otlp |
| `otelcontrollers/ai_attributes.go` | ingest | done | ingest.otlp.AiSpan, AiMessages, ToolCalls; contentflag.FlagMatcher |
| `otelcontrollers/browser_metrics.go` | ingest | done | ingest.otlp.BrowserEvents |
| `otelcontrollers/canonical_spans.go` | ingest | done | ingest.otlp.TraceConverter, telemetry.store |
| `otelcontrollers/codec.go` | ingest | done | ingest.otlp.OtlpHttp |
| `otelcontrollers/exception_builder.go` | ingest | done | ingest.otlp.StackTraces, ExceptionAttributes, LogIssue |
| `otelcontrollers/helpers.go` | ingest | done | ingest.otlp.Attributes, SpanFacts |
| `otelcontrollers/log_throttle.go` | ingest | done | ingest.otlp.LogThrottle |
| `otelcontrollers/logs_converter.go` | ingest | done | ingest.otlp.LogConverter, Events, SessionEvent |
| `otelcontrollers/metric_converter.go` | ingest | done | ingest.otlp.MetricConverter |
| `otelcontrollers/otel.controller.go` | ingest | done | ingest.otlp.TraceExport, LogExport, MetricExport; the profile handler belongs to sdkconfig |
| `otelcontrollers/otlp_json.go` | ingest | done | util.ProtoJson, util.ProtoJsonReader, ingest.otlp.HexIds |
| `otelcontrollers/trace_converter.go` | ingest | done | ingest.otlp.TraceConverter, SpanClassifier, HttpSpan |
| `page.controller.go` | oncall | done | oncall.PageController; archiving issues with a page needs alerting.IssueArchive, SQLite only so far |
| `password_reset.controller.go` | accounts | done | PasswordResetController |
| `pat.controller.go` | accounts | done | PatController |
| `post_mortem.controller.go` | monitors | done | monitors.api.PostMortemController |
| `profile.controller.go` | telemetry | done | telemetry.ProfileController; reads in ProfileReads (SQLite), charts in profiling |
| `project.controller.go` | projects | done | ProjectController; outbox cancellation on delete is a ProjectHooks.BeforeDelete hook for alerting |
| `project_batch.go` | projects | done | ProjectController.batchCreateProjects |
| `prometheus_api.controller.go` | queries | todo | routes registered, handler is Stub.todo |
| `routes.go` | core | done | every route registered in the *Module classes with its Go middleware chain |
| `saved_filter.controller.go` | queries | done | metrics/SavedFilterController |
| `sdk_config.controller.go` | sdkconfig | done | SdkConfigController; the document, hash and targeting are in sdkconfig.document |
| `session.controller.go` | telemetry | done | SessionController; read.SessionReads, SessionEnd; telemetry reads on SQLite only, DuckDB and ClickHouse missing |
| `session_detail.controller.go` | telemetry | done | SessionController.detail and recording, Recordings |
| `session_timeline.controller.go` | telemetry | done | SessionTimelineController, SessionTimeline; read.Breadcrumbs; telemetry reads on SQLite only, DuckDB and ClickHouse missing |
| `setup.controller.go` | agentauth | done | agentauth.SetupController, agentauth.SetupPlan |
| `setup_token.controller.go` | agentauth | done | agentauth.SetupTokenController |
| `slo.controller.go` | alerting | partial | slo/SloController; LogQL definitions need LogQuery, PromQL ones a registered MetricStore (java/engines) |
| `sourcemap.controller.go` | symbolication.upload | done | SourceMapController, SourceMapUpload |
| `span_explorer.controller.go` | telemetry | done | SpanController; read.SpanReads, SpanSearch, SpanGraphs; telemetry reads on SQLite only, DuckDB and ClickHouse missing |
| `status_page.controller.go` | monitors | done | monitors.api.StatusPageController, PublicStatusPages (custom domains through app.StatusDomains) |
| `symbols.controller.go` | symbolication.upload | done | SymbolsController |
| `synthetic_check.controller.go` | monitors | done | monitors.api.SyntheticCheckController; check_results on SQLite only, DuckDB and ClickHouse missing |
| `synthetic_runner.controller.go` | monitors | done | monitors.api.SyntheticRunnerController |
| `task.controller.go` | telemetry | done | TaskController; read.TaskReads; telemetry reads on SQLite only, DuckDB and ClickHouse missing |
| `task_detail.controller.go` | telemetry | done | TaskController.detail, OccurrenceErrors |
| `team.controller.go` | oncall | done | oncall.TeamController |
| `trace_exceptions.go` | telemetry | done | OccurrenceErrors |
| `user_notification_rule.controller.go` | oncall | done | oncall.UserNotificationRuleController |
| `user_preference.controller.go` | accounts | done | PreferencesController |
| `visitor_paths.controller.go` | telemetry | done | VisitorPathsController; read.VisitorPaths, VisitorPathReader; telemetry reads on SQLite only, DuckDB and ClickHouse missing |
| `wellknown.controller.go` | agentauth | done | agentauth.WellKnown, agentauth.Issuer |

## Middleware (`backend/app/middleware`)

| Go | Status | Java |
|---|---|---|
| use_app_auth (AuthenticateBearer, PAT last_used_at throttle) | done | auth.AppAuth |
| agent_gate.go, agent_routes.go | done | auth.AgentGate, auth.AgentRoutes (generated from the Go map) |
| require_project/write/admin/organization_access | done | auth.Access |
| use_client_auth, use_source_map_auth, use_health_token | done | auth.ServiceAuth |
| transactional, buffer_response, OnCommit | done | middleware.Transactional, db.Db.onCommit |
| buffer_body, body_error (RejectBindError, RejectIngestBindError) | done | middleware.Bodies |
| read_deadline (GuardBodyRead) | done | http.RequestBody; Ctx.guardBody re-arms a route budget |
| rate_limit | done | middleware.RateLimit |
| cors | done | middleware.Cors |
| security_headers | done | middleware.SecurityHeaders |
| api_errors, basic_auth_token | done | middleware.ApiErrors |
| DiscardOversizedReport | done | ingest.IngestMiddleware |
| ingest_prefetch, ingest_admission, use_gzip_decompress | done | ingest.BodyPrefetch, AdmissionGate, IngestBody. A request waiting for a slot does not notice its client leaving |
| use_runner_auth | done | monitors.RunnerAuth |
| use_setup_auth | todo | agentauth.SetupAuth (denies everything) |
| self_monitoring | done | monitoring.SelfMonitoring |

## Subsystems and workers

| Go | Domain | Status | Notes |
|---|---|---|---|
| cmd/run.go: services.InitJWT, TRUSTED_PROXIES check, exitOnMisconfiguration | core | done | Main, auth.Jwt, http.IpAddresses |
| cmd/run.go: db.Init, chdb.Init, migrations.Run | core | done | db.Db, db.Connections, db.Migrations (sqlite, sqlite_telemetry, duckdb_telemetry; golang-migrate ledgers for pg and ch); ClickHouse over HTTP (db.ClickHouse) |
| cmd/run.go: startSelfMonitoring, middleware.SelfMonitoring, monitoring.Start*Reporter | ops | done | Main, monitoring.Monitoring, ops.report.Reporters. Go's ClickHouse native pool gauges have no counterpart over HTTP |
| cmd/run.go: storage.Init (local disk / S3) | ingest | done | storage.LocalStore, storage.S3Store |
| backfill.RunDashboards, RunOtelAgentDashboardSources, RunBrowserDefaults, RunBrowserPerformanceDashboards | dashboards | done | dashboards/backfill, from DashboardsModule.migrated |
| cmd/bootstrap.go: BOOTSTRAP_FILE | core | done | app.Bootstrap (dashboards get populated through ProjectHooks once the dashboards domain registers) |
| cmd/seed.go: embedded Run(opts...) | core | n/a | the Java server has no embedding API |
| cache.ProjectCache (+ Postgres LISTEN project_cache_changed) | projects | done | projects.ProjectCache; PgNotify sends the NOTIFY in the write transaction, db.PgListener reloads the announced project and refreshes everything after a reconnect |
| cache.SdkConfigCache (+ LISTEN sdk_config_changed) | sdkconfig | done | SdkConfigCache |
| services.InitSourceMapCache, EnableSymbolicatorDiskCache, scopes.SetParser | symbols | done | SymbolicationModule; the `.tw` artifacts are read and written byte for byte as Go does |
| middleware.InitIngestDrain and the ingest admission gates | ingest | done | ingest.IngestDrain, ingest.AdmissionGate |
| services.InitEmail, SendEmail, RenderEmail | core | done | email.EmailService, email.GoTemplate (the html/template subset the templates use), SMTP with STARTTLS/AUTH PLAIN |
| services.InitTurnstile | accounts | done | accounts.Turnstile |
| services.InitOAuth (SSO providers) | agentauth | done | agentauth.sso.SsoService |
| PostStartupHooks | core | n/a | Module.start |
| outbox.StartDrain (+ RegisterSender, RegisterTerminalHook) | alerting | done | outbox.Drain, sending through alerting.Dispatch |
| oncall.StartEscalator (+ RegisterPageOpener, RulePager, PageResolver) | oncall | done | oncall.Escalator, oncall.Pager |
| notifications.StartEvaluator | alerting | partial | alerting.Evaluator (PolledRules, MetricSeries, HistogramSeries, ReleaseRegression, SloRules), EventAlerts, CheckAlerts; AlertReads has only its SQLite version, DuckDB and ClickHouse are missing |
| synthetics.Start (+ RegisterTransitionWriter) | monitors | done | monitors.engine.Synthetics; the remote runner is monitors.runner.Runner (bin/traceway-java-runner) |
| slo.Start | alerting | done | slo/SloWorker, started by DashboardsModule; its PostgreSQL shard leases have not run against PostgreSQL |
| retention.Start: auth tokens, OAuth sessions, outbox, SQLite/DuckDB telemetry, log cap, recordings, screenshots, profiles, V1 move-over | ops | partial | ops.retention, ops.moveover (SQLite; DuckDB and ClickHouse need their own LegacyRepository). METRIC_ROLLUP_REPAIR, a ClickHouse worker, is not ported |
| recordings.Start (session recording uploader) | ingest | done | ingest.recordings.RecordingUploader |
| services.StartClientMetrics, metric histogram compaction | ingest | done | ingest.client.ClientMetrics, clientmetrics; MetricHistogramRepository.compact is run by ops.retention |
| sourcemapbackfill.Start | symbolication.upload | done | SourceMapFlattening; no time limit per object |
| GuardBodyReads, ReadHeaderTimeout, MaxBytesReader, head limits (431) | core | done | http.RequestBody, http.HttpServer |
| configureClientIP, warnOnUntrustedForwardedFor, SecurityHeaders | core | done | http.ClientIp, middleware.ForwardedForWarning, middleware.SecurityHeaders |
| compressResponses (gzhttp) | core | done | http.Compression: gzip and zstd as gzhttp chooses them, Vary, the uncompressed prefixes |
| static assets: createSPAHandler, /assets, /_app, favicon, robots, /embed/dashboard, status custom domains | core | done | app.CoreModule; the custom-domain lookup is app.StatusDomains, which monitors installs |
| /health, /version, /.well-known/* | core | done |  |
| /mcp, /mcp/write (services/mcpmount) | mcp | done | mcp.protocol (Streamable HTTP with sessions), mcp.catalog, mcp.tools (cli/pkg/mcpserver and cli/pkg/client); knowledge and skills are packaged from `cli/`; tools call the API through mcp.api.InProcessTransport |
| notifySystemd, startMigrationHeartbeat | ops | done | ops.systemd.Systemd |
| ShutdownOnSignal / Shutdown | ops | done | ops.lifecycle.Termination: every Module.stop at the same time within SHUTDOWN_TIMEOUT_SECONDS, then the signal ends the process |
