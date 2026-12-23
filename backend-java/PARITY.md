# Parity with the Go backend

One row per Go controller file (`backend/app/controllers/**`), per middleware file and per subsystem or worker that `backend/cmd/run.go` starts. Status: **done**, **partial**, **todo**. Domain is the Java package and `*Module` that owns it (CONVENTIONS.md). Update the row in the same commit as the port.

Every route of `routes.go` is registered with its exact middleware chain, so authentication and access checks already behave (`middleware.py` passes). A `todo` handler answers 501 `{"error":"not implemented in the Java server yet: <Go handler>"}`.

## Controllers

| Go file | Domain | Status | Notes |
|---|---|---|---|
| `ack.controller.go` | oncall | done | oncall.AckController |
| `agent_connection.controller.go` | agentauth | done | agentauth.AgentConnectionController |
| `ai_trace.controller.go` | telemetry | todo | routes registered, handler is Stub.todo |
| `auth.controller.go` | accounts | done | AuthController (login, scoped login, register, login bundle, has-organizations) |
| `chart.go` | telemetry | todo | routes registered, handler is Stub.todo |
| `clientcontrollers/app_issue_fingerprint.go` | ingest | todo | routes registered, handler is Stub.todo |
| `clientcontrollers/client.controller.go` | ingest | todo | routes registered, handler is Stub.todo |
| `clientcontrollers/log_throttle.go` | ingest | todo | routes registered, handler is Stub.todo |
| `clientcontrollers/profile_ingest.controller.go` | ingest | todo | routes registered, handler is Stub.todo |
| `clientcontrollers/recordings.controller.go` | ingest | todo | routes registered, handler is Stub.todo |
| `contact_method.controller.go` | oncall | done | oncall.ContactMethodController |
| `dashboard.controller.go` | telemetry | todo | routes registered, handler is Stub.todo |
| `dashboard_embed.controller.go` | dashboards | todo | routes registered, handler is Stub.todo |
| `dashboard_io.controller.go` | dashboards | todo | routes registered, handler is Stub.todo |
| `dashboard_template.controller.go` | dashboards | todo | routes registered, handler is Stub.todo |
| `dashboard_widgets.controller.go` | dashboards | todo | routes registered, handler is Stub.todo |
| `dashboards.controller.go` | dashboards | todo | routes registered, handler is Stub.todo |
| `device_auth.controller.go` | agentauth | done | agentauth.DeviceAuthController; services/authserver is DeviceFlow, RefreshFlow and AuthorizationFlow |
| `distributed_trace.controller.go` | telemetry | todo | routes registered, handler is Stub.todo |
| `email_preview.controller.go` | alerting | done | alerting.EmailPreviewController |
| `endpoint.controller.go` | telemetry | todo | routes registered, handler is Stub.todo |
| `endpoint_detail.controller.go` | telemetry | todo | routes registered, handler is Stub.todo |
| `escalation_policy.controller.go` | oncall | done | oncall.EscalationPolicyController |
| `exception_stack_trace.controller.go` | telemetry | todo | routes registered, handler is Stub.todo |
| `health_deep.go` | telemetry | todo | routes registered, handler is Stub.todo |
| `health_deep_ch.go` | telemetry | todo | routes registered, handler is Stub.todo |
| `health_deep_stub.go` | telemetry | todo | routes registered, handler is Stub.todo |
| `incident.controller.go` | monitors | done | monitors.api.IncidentController |
| `instance_url.go` | projects | done | InstanceUrl |
| `invitation.controller.go` | accounts | done | InvitationController |
| `limits.go` | projects | done | ProjectHooks.Limit, AccountHooks.memberLimit / organizationLimit (cloud only; none registered) |
| `log.controller.go` | telemetry | todo | routes registered, handler is Stub.todo |
| `loki_api.controller.go` | queries | todo | routes registered, handler is Stub.todo |
| `member.controller.go` | accounts | done | OrganizationController (members); schedule cleanup on removal is an AccountHooks.MEMBER_REMOVED hook the oncall domain registers |
| `metric_logql.go` | queries | todo | routes registered, handler is Stub.todo |
| `metric_promql.go` | queries | todo | routes registered, handler is Stub.todo |
| `metric_query.controller.go` | queries | todo | routes registered, handler is Stub.todo |
| `metric_record.controller.go` | telemetry | todo | routes registered, handler is Stub.todo |
| `metric_traceql.go` | queries | todo | routes registered, handler is Stub.todo |
| `metrics.controller.go` | queries | todo | routes registered, handler is Stub.todo |
| `multipart_upload.go` | ingest | todo | routes registered, handler is Stub.todo |
| `notification_channel.controller.go` | alerting | done | alerting.NotificationChannelController, one *Adapter per channel type |
| `notification_history.controller.go` | alerting | partial | alerting.NotificationHistoryController; FiredNotificationRepository has only its SQLite version, DuckDB and ClickHouse are missing |
| `notification_rule.controller.go` | alerting | done | alerting.NotificationRuleController |
| `oauth.controller.go` | agentauth | done | agentauth.sso.SsoController; the login session is sealed with AES-GCM instead of gorilla/securecookie, so a login under way does not survive a switch between the servers |
| `oauth_authorize.controller.go` | agentauth | done | agentauth.OauthAuthorizeController |
| `oncall.controller.go` | oncall | done | oncall.OncallController, ScheduleResolver |
| `opampcontrollers/opamp.controller.go` | sdkconfig | todo | routes registered, handler is Stub.todo |
| `organization.controller.go` | accounts | done | OrganizationController |
| `organization_overview.controller.go` | monitors | todo | routes registered, handler is Stub.todo |
| `otel_span.controller.go` | telemetry | todo | routes registered, handler is Stub.todo |
| `otelcontrollers/ai_attributes.go` | ingest | todo | routes registered, handler is Stub.todo |
| `otelcontrollers/browser_metrics.go` | ingest | todo | routes registered, handler is Stub.todo |
| `otelcontrollers/canonical_spans.go` | ingest | todo | routes registered, handler is Stub.todo |
| `otelcontrollers/codec.go` | ingest | todo | routes registered, handler is Stub.todo |
| `otelcontrollers/exception_builder.go` | ingest | todo | routes registered, handler is Stub.todo |
| `otelcontrollers/helpers.go` | ingest | todo | routes registered, handler is Stub.todo |
| `otelcontrollers/log_throttle.go` | ingest | todo | routes registered, handler is Stub.todo |
| `otelcontrollers/logs_converter.go` | ingest | todo | routes registered, handler is Stub.todo |
| `otelcontrollers/metric_converter.go` | ingest | todo | routes registered, handler is Stub.todo |
| `otelcontrollers/otel.controller.go` | ingest | todo | routes registered, handler is Stub.todo |
| `otelcontrollers/otlp_json.go` | ingest | todo | routes registered, handler is Stub.todo |
| `otelcontrollers/trace_converter.go` | ingest | todo | routes registered, handler is Stub.todo |
| `page.controller.go` | oncall | done | oncall.PageController; archiving issues with a page needs alerting.IssueArchive, SQLite only so far |
| `password_reset.controller.go` | accounts | done | PasswordResetController |
| `pat.controller.go` | accounts | done | PatController |
| `post_mortem.controller.go` | monitors | done | monitors.api.PostMortemController |
| `profile.controller.go` | telemetry | todo | routes registered, handler is Stub.todo |
| `project.controller.go` | projects | done | ProjectController; outbox cancellation on delete is a ProjectHooks.BeforeDelete hook for alerting |
| `project_batch.go` | projects | done | ProjectController.batchCreateProjects |
| `prometheus_api.controller.go` | queries | todo | routes registered, handler is Stub.todo |
| `routes.go` | core | done | every route registered in the *Module classes with its Go middleware chain |
| `saved_filter.controller.go` | queries | todo | routes registered, handler is Stub.todo |
| `sdk_config.controller.go` | sdkconfig | todo | routes registered, handler is Stub.todo |
| `session.controller.go` | telemetry | todo | routes registered, handler is Stub.todo |
| `session_detail.controller.go` | telemetry | todo | routes registered, handler is Stub.todo |
| `session_timeline.controller.go` | telemetry | todo | routes registered, handler is Stub.todo |
| `setup.controller.go` | agentauth | done | agentauth.SetupController, agentauth.SetupPlan |
| `setup_token.controller.go` | agentauth | done | agentauth.SetupTokenController |
| `slo.controller.go` | alerting | todo | routes registered, handler is Stub.todo |
| `sourcemap.controller.go` | ingest | todo | routes registered, handler is Stub.todo |
| `span_explorer.controller.go` | telemetry | todo | routes registered, handler is Stub.todo |
| `status_page.controller.go` | monitors | done | monitors.api.StatusPageController, PublicStatusPages (custom domains through app.StatusDomains) |
| `symbols.controller.go` | ingest | todo | routes registered, handler is Stub.todo |
| `synthetic_check.controller.go` | monitors | done | monitors.api.SyntheticCheckController; check_results on SQLite only, DuckDB and ClickHouse missing |
| `synthetic_runner.controller.go` | monitors | done | monitors.api.SyntheticRunnerController |
| `task.controller.go` | telemetry | todo | routes registered, handler is Stub.todo |
| `task_detail.controller.go` | telemetry | todo | routes registered, handler is Stub.todo |
| `team.controller.go` | oncall | done | oncall.TeamController |
| `trace_exceptions.go` | telemetry | todo | routes registered, handler is Stub.todo |
| `user_notification_rule.controller.go` | oncall | done | oncall.UserNotificationRuleController |
| `user_preference.controller.go` | accounts | done | PreferencesController |
| `visitor_paths.controller.go` | telemetry | todo | routes registered, handler is Stub.todo |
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
| DiscardOversizedReport | todo | ingest |
| ingest_prefetch, ingest_admission, use_gzip_decompress | todo | ingest.IngestMiddleware |
| use_runner_auth | done | monitors.RunnerAuth |
| use_setup_auth | done | agentauth.SetupAuth |
| self_monitoring | todo |  |

## Subsystems and workers

| Go | Domain | Status | Notes |
|---|---|---|---|
| cmd/run.go: services.InitJWT, TRUSTED_PROXIES check, exitOnMisconfiguration | core | done | Main, auth.Jwt, http.IpAddresses |
| cmd/run.go: db.Init, chdb.Init, migrations.Run | core | done | db.Db, db.Connections, db.Migrations (sqlite, sqlite_telemetry, duckdb_telemetry; golang-migrate ledgers for pg and ch); ClickHouse over HTTP (db.ClickHouse) |
| cmd/run.go: startSelfMonitoring, middleware.SelfMonitoring, monitoring.Start*Reporter | selfmonitoring | todo | MONITORING_TRACEWAY_URL is read into Config and ignored |
| cmd/run.go: storage.Init (local disk / S3) | ingest | todo | STORAGE_* read into Config only |
| backfill.RunDashboards, RunOtelAgentDashboardSources, RunBrowserDefaults, RunBrowserPerformanceDashboards | dashboards | todo | put them in DashboardsModule.migrated |
| cmd/bootstrap.go: BOOTSTRAP_FILE | core | done | app.Bootstrap (dashboards get populated through ProjectHooks once the dashboards domain registers) |
| cmd/seed.go: embedded Run(opts...) | core | n/a | the Java server has no embedding API |
| cache.ProjectCache (+ Postgres LISTEN project_cache_changed) | projects | done | projects.ProjectCache; PgNotify sends the NOTIFY in the write transaction, db.PgListener reloads the announced project and refreshes everything after a reconnect |
| cache.SdkConfigCache (+ LISTEN sdk_config_changed) | sdkconfig | todo |  |
| services.InitSourceMapCache, EnableSymbolicatorDiskCache, scopes.SetParser | ingest | todo | SOURCEMAP_* in Config |
| middleware.InitIngestDrain and the ingest admission gates | ingest | todo | ingest.IngestMiddleware pass-through placeholders |
| services.InitEmail, SendEmail, RenderEmail | core | done | email.EmailService, email.GoTemplate (the html/template subset the templates use), SMTP with STARTTLS/AUTH PLAIN |
| services.InitTurnstile | accounts | done | accounts.Turnstile |
| services.InitOAuth (SSO providers) | agentauth | done | agentauth.sso.SsoService |
| PostStartupHooks | core | n/a | Module.start |
| outbox.StartDrain (+ RegisterSender, RegisterTerminalHook) | alerting | done | outbox.Drain, sending through alerting.Dispatch |
| oncall.StartEscalator (+ RegisterPageOpener, RulePager, PageResolver) | oncall | done | oncall.Escalator, oncall.Pager |
| notifications.StartEvaluator | alerting | partial | alerting.Evaluator (PolledRules, MetricSeries, HistogramSeries, ReleaseRegression, SloRules), EventAlerts, CheckAlerts; AlertReads has only its SQLite version, DuckDB and ClickHouse are missing |
| synthetics.Start (+ RegisterTransitionWriter) | monitors | done | monitors.engine.Synthetics; the remote runner is monitors.runner.Runner (bin/traceway-java-runner) |
| slo.Start | alerting | todo |  |
| retention.Start: auth tokens, OAuth sessions, outbox, SQLite/DuckDB telemetry, log cap, recordings, screenshots, profiles | telemetry | todo | the auth-token prune repository methods exist (PersonalAccessTokenRepository.pruneExpired, AgentWriteEventRepository.pruneOlderThan) |
| recordings.Start (session recording uploader) | ingest | todo |  |
| services.StartClientMetrics, metric histogram compaction | ingest | todo | startup.py test_compaction |
| sourcemapbackfill.Start | ingest | todo |  |
| GuardBodyReads, ReadHeaderTimeout, MaxBytesReader, head limits (431) | core | done | http.RequestBody, http.HttpServer |
| configureClientIP, warnOnUntrustedForwardedFor, SecurityHeaders | core | done | http.ClientIp, middleware.ForwardedForWarning, middleware.SecurityHeaders |
| compressResponses (gzhttp) | core | done | http.Compression: gzip and zstd as gzhttp chooses them, Vary, the uncompressed prefixes |
| static assets: createSPAHandler, /assets, /_app, favicon, robots, /embed/dashboard, status custom domains | core | done | app.CoreModule; the custom-domain lookup is app.StatusDomains, which monitors installs |
| /health, /version, /.well-known/* | core | done |  |
| /mcp, /mcp/write (services/mcpmount) | mcp | done | mcp.protocol (Streamable HTTP with sessions), mcp.catalog, mcp.tools (cli/pkg/mcpserver and cli/pkg/client); knowledge and skills are packaged from `cli/`; tools call the API through mcp.api.InProcessTransport |
| notifySystemd, startMigrationHeartbeat | core | todo | no sd_notify |
| ShutdownOnSignal / Shutdown | core | partial | SIGTERM stops Jetty, then Module.stop in reverse order; worker handoff belongs to each worker |
