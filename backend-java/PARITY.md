# Parity with the Go backend

One row per Go controller file (`backend/app/controllers/**`), per middleware file and per subsystem or worker that `backend/cmd/run.go` starts. Status: **done**, **partial**, **todo**. Domain is the Java package and `*Module` that owns it (CONVENTIONS.md). Update the row in the same commit as the port.

Every route of `routes.go` is registered with its exact middleware chain, so authentication and access checks already behave (`middleware.py` passes). A `todo` handler answers 501 `{"error":"not implemented in the Java server yet: <Go handler>"}`.

## Controllers

| Go file | Domain | Status | Notes |
|---|---|---|---|
| `ack.controller.go` | oncall | todo | routes registered, handler is Stub.todo |
| `agent_connection.controller.go` | agentauth | todo | routes registered, handler is Stub.todo |
| `ai_trace.controller.go` | telemetry | done | AiTraceController; reads in read.AiReads, AiConversations |
| `auth.controller.go` | accounts | done | AuthController (login, scoped login, register, login bundle, has-organizations) |
| `chart.go` | telemetry | done | read.Charts, ChartBinning, SqliteCharts |
| `clientcontrollers/app_issue_fingerprint.go` | ingest | done | ingest.hash.ExceptionHash |
| `clientcontrollers/client.controller.go` | ingest | done | ingest.report (ReportHandler, ReportConverter) |
| `clientcontrollers/log_throttle.go` | ingest | done | ingest.report.MessageThrottle, ingest.ClientLogLimiter |
| `clientcontrollers/profile_ingest.controller.go` | profiling | done | ProfileIngestController; pprof decoding in profiling.pprof, OTLP profiles in OtlpProfileDecoder |
| `clientcontrollers/recordings.controller.go` | ingest | done | ingest.recordings.RecordingsHandler |
| `contact_method.controller.go` | oncall | todo | routes registered, handler is Stub.todo |
| `dashboard.controller.go` | telemetry | done | HomeController, HomeMetrics, SetupGuide |
| `dashboard_embed.controller.go` | dashboards | todo | routes registered, handler is Stub.todo |
| `dashboard_io.controller.go` | dashboards | todo | routes registered, handler is Stub.todo |
| `dashboard_template.controller.go` | dashboards | todo | routes registered, handler is Stub.todo |
| `dashboard_widgets.controller.go` | dashboards | todo | routes registered, handler is Stub.todo |
| `dashboards.controller.go` | dashboards | todo | routes registered, handler is Stub.todo |
| `device_auth.controller.go` | agentauth | todo | routes registered, handler is Stub.todo |
| `distributed_trace.controller.go` | telemetry | done | DistributedTraceController, DistributedTrace, SpanParents |
| `email_preview.controller.go` | alerting | todo | routes registered, handler is Stub.todo |
| `endpoint.controller.go` | telemetry | done | EndpointController; read.EndpointReads |
| `endpoint_detail.controller.go` | telemetry | done | EndpointController.detail, OccurrenceErrors |
| `escalation_policy.controller.go` | oncall | todo | routes registered, handler is Stub.todo |
| `exception_stack_trace.controller.go` | telemetry | done | IssueController, Recordings; read.ExceptionReads, ExceptionRecording |
| `health_deep.go` | telemetry | todo | routes registered, handler is Stub.todo |
| `health_deep_ch.go` | telemetry | todo | routes registered, handler is Stub.todo |
| `health_deep_stub.go` | telemetry | todo | routes registered, handler is Stub.todo |
| `incident.controller.go` | monitors | done | monitors.api.IncidentController |
| `instance_url.go` | projects | done | InstanceUrl |
| `invitation.controller.go` | accounts | done | InvitationController |
| `limits.go` | projects | done | ProjectHooks.Limit, AccountHooks.memberLimit / organizationLimit (cloud only; none registered) |
| `log.controller.go` | telemetry | done | LogController; read.LogReads, LogSearch, LogHistogram |
| `loki_api.controller.go` | queries | todo | routes registered, handler is Stub.todo |
| `member.controller.go` | accounts | done | OrganizationController (members); schedule cleanup on removal is an AccountHooks.MEMBER_REMOVED hook the oncall domain registers |
| `metric_logql.go` | queries | todo | routes registered, handler is Stub.todo |
| `metric_promql.go` | queries | todo | routes registered, handler is Stub.todo |
| `metric_query.controller.go` | queries | todo | routes registered, handler is Stub.todo |
| `metric_record.controller.go` | telemetry | done | HomeController.stats |
| `metric_traceql.go` | queries | todo | routes registered, handler is Stub.todo |
| `metrics.controller.go` | queries | todo | routes registered, handler is Stub.todo |
| `multipart_upload.go` | symbolication.upload | done | UploadForm on http.multipart; a boundary in RFC 2231 continuations is not read |
| `notification_channel.controller.go` | alerting | todo | routes registered, handler is Stub.todo |
| `notification_history.controller.go` | alerting | todo | routes registered, handler is Stub.todo |
| `notification_rule.controller.go` | alerting | todo | routes registered, handler is Stub.todo |
| `oauth.controller.go` | agentauth | todo | routes registered, handler is Stub.todo |
| `oauth_authorize.controller.go` | agentauth | todo | routes registered, handler is Stub.todo |
| `oncall.controller.go` | oncall | todo | routes registered, handler is Stub.todo |
| `opampcontrollers/opamp.controller.go` | sdkconfig.opamp | done | OpampController, with the capture progress stages in CaptureProgressRecorder |
| `organization.controller.go` | accounts | done | OrganizationController |
| `organization_overview.controller.go` | monitors | done | telemetry.overview: OrganizationOverviewController, Servers, Issues |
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
| `page.controller.go` | oncall | todo | routes registered, handler is Stub.todo |
| `password_reset.controller.go` | accounts | done | PasswordResetController |
| `pat.controller.go` | accounts | done | PatController |
| `post_mortem.controller.go` | monitors | done | monitors.api.PostMortemController |
| `profile.controller.go` | telemetry | done | telemetry.ProfileController; reads in ProfileReads (SQLite), charts in profiling |
| `project.controller.go` | projects | done | ProjectController; outbox cancellation on delete is a ProjectHooks.BeforeDelete hook for alerting |
| `project_batch.go` | projects | done | ProjectController.batchCreateProjects |
| `prometheus_api.controller.go` | queries | todo | routes registered, handler is Stub.todo |
| `routes.go` | core | done | every route registered in the *Module classes with its Go middleware chain |
| `saved_filter.controller.go` | queries | todo | routes registered, handler is Stub.todo |
| `sdk_config.controller.go` | sdkconfig | done | SdkConfigController; the document, hash and targeting are in sdkconfig.document |
| `session.controller.go` | telemetry | done | SessionController; read.SessionReads, SessionEnd |
| `session_detail.controller.go` | telemetry | done | SessionController.detail and recording, Recordings |
| `session_timeline.controller.go` | telemetry | done | SessionTimelineController, SessionTimeline; read.Breadcrumbs |
| `setup.controller.go` | agentauth | todo | routes registered, handler is Stub.todo |
| `setup_token.controller.go` | agentauth | todo | routes registered, handler is Stub.todo |
| `slo.controller.go` | alerting | todo | routes registered, handler is Stub.todo |
| `sourcemap.controller.go` | symbolication.upload | done | SourceMapController, SourceMapUpload |
| `span_explorer.controller.go` | telemetry | done | SpanController; read.SpanReads, SpanSearch, SpanGraphs |
| `status_page.controller.go` | monitors | done | monitors.api.StatusPageController, PublicStatusPages (custom domains through app.StatusDomains) |
| `symbols.controller.go` | symbolication.upload | done | SymbolsController |
| `synthetic_check.controller.go` | monitors | done | monitors.api.SyntheticCheckController; check_results on SQLite only, DuckDB and ClickHouse missing |
| `synthetic_runner.controller.go` | monitors | done | monitors.api.SyntheticRunnerController |
| `task.controller.go` | telemetry | done | TaskController; read.TaskReads |
| `task_detail.controller.go` | telemetry | done | TaskController.detail, OccurrenceErrors |
| `team.controller.go` | oncall | todo | routes registered, handler is Stub.todo |
| `trace_exceptions.go` | telemetry | done | OccurrenceErrors |
| `user_notification_rule.controller.go` | oncall | todo | routes registered, handler is Stub.todo |
| `user_preference.controller.go` | accounts | done | PreferencesController |
| `visitor_paths.controller.go` | telemetry | done | VisitorPathsController; read.VisitorPaths, VisitorPathReader |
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
| self_monitoring | todo |  |

## Subsystems and workers

| Go | Domain | Status | Notes |
|---|---|---|---|
| cmd/run.go: services.InitJWT, TRUSTED_PROXIES check, exitOnMisconfiguration | core | done | Main, auth.Jwt, http.IpAddresses |
| cmd/run.go: db.Init, chdb.Init, migrations.Run | core | done | db.Db, db.Connections, db.Migrations (sqlite, sqlite_telemetry, duckdb_telemetry; golang-migrate ledgers for pg and ch); ClickHouse over HTTP (db.ClickHouse) |
| cmd/run.go: startSelfMonitoring, middleware.SelfMonitoring, monitoring.Start*Reporter | selfmonitoring | todo | MONITORING_TRACEWAY_URL is read into Config and ignored |
| cmd/run.go: storage.Init (local disk / S3) | ingest | done | storage.LocalStore, storage.S3Store |
| backfill.RunDashboards, RunOtelAgentDashboardSources, RunBrowserDefaults, RunBrowserPerformanceDashboards | dashboards | todo | put them in DashboardsModule.migrated |
| cmd/bootstrap.go: BOOTSTRAP_FILE | core | done | app.Bootstrap (dashboards get populated through ProjectHooks once the dashboards domain registers) |
| cmd/seed.go: embedded Run(opts...) | core | n/a | the Java server has no embedding API |
| cache.ProjectCache (+ Postgres LISTEN project_cache_changed) | projects | done | projects.ProjectCache; PgNotify sends the NOTIFY in the write transaction, db.PgListener reloads the announced project and refreshes everything after a reconnect |
| cache.SdkConfigCache (+ LISTEN sdk_config_changed) | sdkconfig | done | SdkConfigCache |
| services.InitSourceMapCache, EnableSymbolicatorDiskCache, scopes.SetParser | ingest | todo | SOURCEMAP_* in Config |
| middleware.InitIngestDrain and the ingest admission gates | ingest | done | ingest.IngestDrain, ingest.AdmissionGate |
| services.InitEmail, SendEmail, RenderEmail | core | done | email.EmailService, email.GoTemplate (the html/template subset the templates use), SMTP with STARTTLS/AUTH PLAIN |
| services.InitTurnstile | accounts | done | accounts.Turnstile |
| services.InitOAuth (SSO providers) | agentauth | todo |  |
| PostStartupHooks | core | n/a | Module.start |
| outbox.StartDrain (+ RegisterSender, RegisterTerminalHook) | alerting | todo |  |
| oncall.StartEscalator (+ RegisterPageOpener, RulePager, PageResolver) | oncall | todo |  |
| notifications.StartEvaluator | alerting | todo |  |
| synthetics.Start (+ RegisterTransitionWriter) | monitors | done | monitors.engine.Synthetics; the remote runner is monitors.runner.Runner (bin/traceway-java-runner) |
| slo.Start | alerting | todo |  |
| retention.Start: auth tokens, OAuth sessions, outbox, SQLite/DuckDB telemetry, log cap, recordings, screenshots, profiles | telemetry | todo | the auth-token prune repository methods exist (PersonalAccessTokenRepository.pruneExpired, AgentWriteEventRepository.pruneOlderThan) |
| recordings.Start (session recording uploader) | ingest | done | ingest.recordings.RecordingUploader |
| services.StartClientMetrics, metric histogram compaction | ingest | done | ingest.client.ClientMetrics, clientmetrics; MetricHistogramRepository.compact is run by ops.retention |
| sourcemapbackfill.Start | symbolication.upload | done | SourceMapFlattening; no time limit per object |
| GuardBodyReads, ReadHeaderTimeout, MaxBytesReader, head limits (431) | core | done | http.RequestBody, http.HttpServer |
| configureClientIP, warnOnUntrustedForwardedFor, SecurityHeaders | core | done | http.ClientIp, middleware.ForwardedForWarning, middleware.SecurityHeaders |
| compressResponses (gzhttp) | core | partial | gzip, Vary and the uncompressed prefixes done; gzhttp prefers zstd when a client offers it, the Java server answers gzip |
| static assets: createSPAHandler, /assets, /_app, favicon, robots, /embed/dashboard, status custom domains | core | done | app.CoreModule; the custom-domain lookup is app.StatusDomains, which monitors installs |
| /health, /version, /.well-known/* | core | done |  |
| /mcp, /mcp/write (services/mcpmount) | mcp | partial | bearer check with the resource_metadata challenge done (mcp.McpAuth); the MCP server itself is Stub.todo |
| notifySystemd, startMigrationHeartbeat | core | todo | no sd_notify |
| ShutdownOnSignal / Shutdown | core | partial | SIGTERM stops Jetty, then Module.stop in reverse order; worker handoff belongs to each worker |
