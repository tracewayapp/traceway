# Where the Go code went

For whoever carries a change of `backend/` over. Everything in the tables is ported; what a client can still tell apart is under
*Known differences* in `README.md`. Class names are unique, so they are given without their package; `controllers/X` answers for
`services/<area>/X`.

## Controllers (`backend/app/controllers`)

| Go | Java |
|---|---|
| `auth`, `password_reset` | `LoginController`, `AuthController`, `PasswordResetService` |
| `user_preference` | `AccountController`, `PreferenceService` |
| `organization`, `member`, `invitation` | `OrganizationController`, `MemberController`, `OrganizationInvitationController`, `InvitationController` |
| `organization_overview`, `organization_explore` | `OrganizationOverviewController`, `services/overview` |
| `filter_suggestions.go`, `field_operator.go` | `SuggestionService`, `FieldFilters`, `FieldCondition` |
| `service_map.go`, `trace_list.go` | `ServiceMaps`, `TraceLists` |
| `limits.go` | `PlanLimits` |
| `project`, `project_batch.go`, `instance_url.go` | `ProjectController`, `ProjectBatch`, `InstanceUrl` |
| `pat`, `agent_connection` | `PersonalAccessTokenController`, `AgentConnectionController` |
| `device_auth`, `oauth_authorize`, `wellknown` | `DeviceAuthController`, `TokenController`, `OauthAuthorizeController`, `OauthClientController`, `WellKnownController`; `services/authserver` |
| `oauth` | `SsoController`, `services/sso` |
| `setup`, `setup_token` | `SetupController`, `SetupDraftController`, `SetupTokenController`; `services/setup` |
| `sdk_config`, `opampcontrollers/opamp` | `SdkConfigController`, `SdkCaptureController`, `OpampController`; `services/sdkconfig` |
| `dashboard`, `metric_record` | `HomeController` |
| `dashboards`, `dashboard_widgets`, `dashboard_template`, `dashboard_io` | `DashboardController`, `WidgetController`, `StarredWidgetController`, `DashboardTemplateController`, `DashboardTransferController`; `services/grafana` |
| `dashboard_embed` | `EmbedController` |
| `metrics`, `metric_query`, `metric_promql.go`, `metric_logql.go`, `metric_traceql.go` | `MetricPageController`, `MetricQueryController`, `MetricDiscoveryController`; `services/metrics` |
| `prometheus_api`, `loki_api` | `PrometheusController`, `LokiController` |
| `saved_filter` | `SavedFilterController`, `SavedQuery`, `SavedChip` |
| `endpoint`, `endpoint_detail`, `task`, `task_detail`, `trace_exceptions.go` | `EndpointController`, `TaskController` |
| `exception_stack_trace` | `IssueController` |
| `ai_trace` | `AiTraceController`, `AiConversationController` |
| `session`, `session_detail`, `session_timeline`, `visitor_paths` | `SessionController`, `VisitorPathsController` |
| `log`, `chart.go` | `LogController` |
| `span_explorer`, `otel_span`, `distributed_trace` | `SpanController`, `DistributedTraceController` |
| `profile` | `ProfileController` |
| `slo` | `SloController`, `services/slo` |
| `notification_channel`, `notification_rule`, `notification_history`, `email_preview` | `NotificationChannelController`, `NotificationRuleController`, `NotificationHistoryController`, `EmailPreviewController` |
| `oncall`, `team`, `escalation_policy`, `page`, `ack`, `contact_method`, `user_notification_rule` | `ScheduleController`, `ScheduleOverrideController`, `OncallController`, `TeamController`, `EscalationPolicyController`, `PageController`, `AckController`, `ContactMethodController`, `PersonalRuleController` |
| `synthetic_check`, `synthetic_runner` | `SyntheticCheckController`, `SyntheticRunnerController` |
| `incident`, `post_mortem`, `status_page` | `IncidentController`, `PostMortemController`, `StatusPageController`, `PublicStatusPageController` |
| `sourcemap`, `symbols`, `multipart_upload.go` | `SourceMapController`, `SymbolController`; `web/multipart` |
| `health_deep.go`, `health_deep_ch.go`, `health_deep_stub.go` | `DeepHealthController` |
| `clientcontrollers/*` | `ReportController`, `RecordingController`, `ProfileIngestController`; `services/ingest/report`, `services/ingest/hash` |
| `otelcontrollers/*` | `OtlpController`, `web/otlp`, `services/ingest/otlp`, `services/profiling` |

## Middleware (`backend/app/middleware`)

| Go | Java |
|---|---|
| `UseAppAuth`, the agent gate and `agentRoutes` | `Authentication` and `AgentGate`, behind `@SignedIn` and `@AgentAccess` |
| `RequireProjectAccess`, `RequireWriteAccess`, `RequireOrganizationAccess`, `RequireAdminAccess` | `@ProjectAccess`, `@OrganizationAccess`, checked by `AccessInterceptor` |
| `UseClientAuth`, `UseSourceMapAuth`, `UseHealthToken`, `UseRunnerAuth`, `UseSetupAuth` | `@IngestToken`, `@UploadToken`, `@HealthToken`, `@RunnerSecret`, `@SetupToken` |
| `Transactional`, `OnCommit` | `@Transactional` on the service, `AfterCommit` |
| `BufferAuthBody`, `GuardBodyRead`, `RejectBindError` | `@MaxBody`, `RequestBody`, `BodyErrors` |
| `RateLimitPerIP` and the others | `@RateLimited` |
| the ingest prefetch, gzip and admission gate | `@Admission`, `UploadBody`, `AdmissionGate` |
| `CORS*`, `SecurityHeaders`, `warnOnUntrustedForwardedFor`, `configureClientIP` | `CrossOriginFilter`, `SecurityHeadersFilter`, `ForwardedForFilter`, `ClientIp` |
| `PrometheusErrors`, `LokiErrors`, `BasicAuthToken` | `PrometheusErrors`, `LokiErrors`, `BasicCredentials` |
| `SelfMonitoring` | `ApiRequestFilter`, `monitoring` |

## Start, workers and engines

| Go | Java |
|---|---|
| `cmd/run.go`, `cmd/bootstrap.go`, `cmd/seed.go` | `app`: `Server`, `Startup`, `Bootstrap`, `Seed` |
| the hooks of an embedding application | `ext`, and the beans listed under *Extensions* in `README.md` |
| `db`, `chdb`, `migrations` | `db`; ClickHouse is read over its HTTP port |
| `cache.ProjectCache`, `cache.SdkConfigCache` | `ProjectCache`, `SdkConfigCache` |
| `outbox`, `notifications` | `services/outbox`, `services/notifications` |
| `oncall`, `synthetics`, `slo`, `retention`, the V1 move-over, the rollup repair | `services/oncall`, `services/synthetics`, `services/slo`, `services/retention`, `services/moveover`, `services/rollup` |
| `recordings`, `clientmetrics`, `sdkconfig`, `services/contentflag` | the packages of the same name in `services` |
| the symbolicator | `symbolicator`, `services/symbolication`; it reads and writes the same artifacts |
| `promquery`, `logquery`, `tracequery` | `query`; Prometheus' own test scripts pass |
| `services/mcpmount` and the MCP parts of `cli/` | `mcp` |
| `services` email | `services/email` |
| `traceway`, `monitoring` | `monitoring` |
| the static files of the dashboard, status domains | `web/frontend` |
