package controllers

import (
	"net/http"
	"strconv"
	"time"

	"github.com/tracewayapp/traceway/backend/v2/app/config"
	"github.com/tracewayapp/traceway/backend/v2/app/controllers/clientcontrollers"
	"github.com/tracewayapp/traceway/backend/v2/app/controllers/opampcontrollers"
	"github.com/tracewayapp/traceway/backend/v2/app/controllers/otelcontrollers"
	"github.com/tracewayapp/traceway/backend/v2/app/middleware"

	"github.com/gin-gonic/gin"
)

var ExtensionRoutes []func(router *gin.RouterGroup)

var postPreflight = []string{http.MethodPost, http.MethodOptions}

type PaginationParams struct {
	Page     int `json:"page" binding:"min=1"`
	PageSize int `json:"pageSize" binding:"min=1,max=100"`
}

type PaginatedResponse[T any] struct {
	Data       []T        `json:"data"`
	Pagination Pagination `json:"pagination"`
}

type Pagination struct {
	Page       int   `json:"page"`
	PageSize   int   `json:"pageSize"`
	Total      int64 `json:"total"`
	TotalPages int64 `json:"totalPages"`
}

func paginationFromQuery(ctx *gin.Context) (int, int) {
	page, _ := strconv.Atoi(ctx.DefaultQuery("page", "1"))
	if page < 1 {
		page = 1
	}
	pageSize, _ := strconv.Atoi(ctx.DefaultQuery("pageSize", "25"))
	if pageSize < 1 {
		pageSize = 25
	}
	if pageSize > 100 {
		pageSize = 100
	}
	return page, pageSize
}

func buildPagination(page, pageSize, total int) Pagination {
	totalPages := int64(0)
	if total > 0 {
		totalPages = int64((total + pageSize - 1) / pageSize)
	}
	return Pagination{Page: page, PageSize: pageSize, Total: int64(total), TotalPages: totalPages}
}

func RegisterControllers(router *gin.RouterGroup) {
	router.OPTIONS("/report", middleware.CORSReport)
	router.POST("/report", middleware.CORSReport, middleware.UseClientAuth, middleware.PrefetchReportBody, middleware.IngestAdmission, middleware.UseGzip, clientcontrollers.ClientController.Report)

	router.OPTIONS("/recordings", middleware.CORSReport)
	router.POST("/recordings", middleware.CORSReport, middleware.UseClientAuth, middleware.PrefetchReportBody, middleware.IngestAdmission, middleware.UseGzip, clientcontrollers.RecordingsController.Ingest)

	router.OPTIONS("/profiles/ingest", middleware.CORSReport)
	router.POST("/profiles/ingest", middleware.CORSReport, middleware.UseClientAuth, middleware.PrefetchReportBody, middleware.IngestAdmission, middleware.UseGzip, clientcontrollers.ProfileIngestController.Ingest)

	otelGroup := router.Group("/otel")
	otelGroup.OPTIONS("/v1/traces", middleware.CORSReport)
	otelGroup.OPTIONS("/v1/metrics", middleware.CORSReport)
	otelGroup.OPTIONS("/v1/logs", middleware.CORSReport)
	otelGroup.OPTIONS("/v1development/profiles", middleware.CORSReport)
	otelGroup.POST("/v1/traces", middleware.CORSReport, middleware.UseClientAuth, otelcontrollers.PrefetchBody, middleware.IngestAdmission, otelcontrollers.OtelController.ExportTraces)
	otelGroup.POST("/v1/metrics", middleware.CORSReport, middleware.UseClientAuth, otelcontrollers.PrefetchMetricsBody, middleware.MetricsAdmission, otelcontrollers.OtelController.ExportMetrics)
	otelGroup.POST("/v1/logs", middleware.CORSReport, middleware.UseClientAuth, otelcontrollers.PrefetchBody, middleware.IngestAdmission, otelcontrollers.OtelController.ExportLogs)
	otelGroup.POST("/v1development/profiles", middleware.CORSReport, middleware.UseClientAuth, otelcontrollers.PrefetchBody, middleware.IngestAdmission, otelcontrollers.OtelController.ExportProfiles)
	otelGroup.OPTIONS("/v1/opamp", middleware.OpampCors)
	otelGroup.POST("/v1/opamp", middleware.OpampCors, middleware.UseClientAuth, middleware.OpampAdmission, opampcontrollers.OpampController.Poll)

	router.GET("/projects", middleware.UseAppAuth, ProjectController.ListProjects)
	router.POST("/projects", middleware.UseAppAuth, middleware.RequireProjectAccess, ProjectController.CreateProject)
	router.POST("/projects/batch", middleware.UseAppAuth, middleware.Transactional, ProjectController.BatchCreateProjects)
	router.PUT("/projects", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.RequireWriteAccess, ProjectController.UpdateProject)
	router.DELETE("/projects", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.RequireWriteAccess, ProjectController.DeleteProject)

	router.GET("/health/deep", middleware.UseHealthDeepToken, HealthDeepController.Get)

	if config.Config.EmailPreviewEnabled == "true" {
		router.GET("/email-preview", EmailPreviewController.Index)
		router.GET("/email-preview/:template", EmailPreviewController.Show)
	}

	router.POST("/stats", middleware.UseAppAuth, middleware.RequireProjectAccess, MetricRecordController.FindHomepageStats)
	router.GET("/dashboard", middleware.UseAppAuth, middleware.RequireProjectAccess, DashboardController.GetDashboard)
	router.GET("/dashboard/overview", middleware.UseAppAuth, middleware.RequireProjectAccess, DashboardController.GetDashboardOverview)

	router.GET("/metrics/application", middleware.UseAppAuth, middleware.RequireProjectAccess, MetricsController.GetApplicationMetrics)
	router.GET("/metrics/stats", middleware.UseAppAuth, middleware.RequireProjectAccess, MetricsController.GetStatsMetrics)
	router.GET("/metrics/server", middleware.UseAppAuth, middleware.RequireProjectAccess, MetricsController.GetServerMetrics)

	router.POST("/metrics/query", middleware.UseAppAuth, middleware.RequireProjectAccess, MetricQueryController.Query)
	router.POST("/metrics/exemplars", middleware.UseAppAuth, middleware.RequireProjectAccess, MetricQueryController.Exemplars)
	router.GET("/metrics/discover", middleware.UseAppAuth, middleware.RequireProjectAccess, MetricQueryController.Discover)
	router.GET("/metrics/discover/instances", middleware.UseAppAuth, middleware.RequireProjectAccess, MetricQueryController.DiscoverInstances)
	router.GET("/metrics/discover/tags", middleware.UseAppAuth, middleware.RequireProjectAccess, MetricQueryController.DiscoverTags)
	router.GET("/metrics/discover/org", middleware.UseAppAuth, MetricQueryController.DiscoverOrg)
	router.PUT("/metrics/registry", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.RequireWriteAccess, MetricQueryController.UpdateRegistry)

	prometheus := router.Group("/prometheus/:projectId/api/v1", middleware.PrometheusErrors, middleware.BasicAuthToken, middleware.UseAppAuth, middleware.RequireProjectAccess)
	for _, method := range []string{http.MethodGet, http.MethodPost} {
		prometheus.Handle(method, "/query", PrometheusAPIController.Query)
		prometheus.Handle(method, "/query_range", PrometheusAPIController.QueryRange)
		prometheus.Handle(method, "/series", PrometheusAPIController.Series)
		prometheus.Handle(method, "/labels", PrometheusAPIController.Labels)
		prometheus.Handle(method, "/query_exemplars", PrometheusAPIController.QueryExemplars)
		prometheus.Handle(method, "/format_query", PrometheusAPIController.FormatQuery)
	}
	prometheus.GET("/label/:name/values", PrometheusAPIController.LabelValues)
	prometheus.GET("/metadata", PrometheusAPIController.Metadata)
	prometheus.GET("/status/buildinfo", PrometheusAPIController.BuildInfo)

	loki := router.Group("/loki/:projectId/loki/api/v1", middleware.LokiErrors, middleware.BasicAuthToken, middleware.UseAppAuth, middleware.RequireProjectAccess)
	for _, method := range []string{http.MethodGet, http.MethodPost} {
		loki.Handle(method, "/query", LokiAPIController.Query)
		loki.Handle(method, "/query_range", LokiAPIController.QueryRange)
		loki.Handle(method, "/series", LokiAPIController.Series)
		loki.Handle(method, "/labels", LokiAPIController.Labels)
		loki.Handle(method, "/index/stats", LokiAPIController.IndexStats)
	}
	loki.GET("/label", LokiAPIController.Labels)
	loki.GET("/label/:name/values", LokiAPIController.LabelValues)
	loki.GET("/detected_fields", LokiAPIController.DetectedFields)
	loki.GET("/detected_labels", LokiAPIController.DetectedLabels)
	loki.GET("/patterns", LokiAPIController.Patterns)
	loki.GET("/index/volume", LokiAPIController.Volume)
	loki.GET("/index/volume_range", LokiAPIController.VolumeRange)
	loki.GET("/status/buildinfo", LokiAPIController.BuildInfo)

	router.GET("/dashboards", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.Transactional, DashboardsController.List)
	router.POST("/dashboards", middleware.UseAppAuth, middleware.Transactional, DashboardsController.Create)
	router.GET("/dashboards/library", middleware.UseAppAuth, middleware.Transactional, DashboardsController.Library)
	router.POST("/dashboards/populate-defaults", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.RequireWriteAccess, middleware.Transactional, DashboardsController.PopulateDefaults)
	router.GET("/dashboards/starred", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.Transactional, DashboardsController.ListStarred)
	router.PUT("/dashboards/reorder", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.RequireWriteAccess, middleware.Transactional, DashboardsController.Reorder)
	router.POST("/dashboards/:id/embed-token", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.RequireWriteAccess, middleware.Transactional, DashboardsController.CreateEmbedToken)
	router.GET("/embedded-dashboards/:uuid", middleware.RateLimitPerIP(embedOpensPerMinute, time.Minute), DashboardsController.GetEmbed)
	router.GET("/embedded-dashboards/:uuid/widgets/:wid", middleware.RateLimitPerIP(embedWidgetReadsPerMinute, time.Minute), DashboardsController.GetEmbedWidget)
	router.GET("/dashboards/:id", middleware.UseAppAuth, middleware.Transactional, DashboardsController.Get)
	router.PUT("/dashboards/:id", middleware.UseAppAuth, middleware.Transactional, DashboardsController.Update)
	router.DELETE("/dashboards/:id", middleware.UseAppAuth, middleware.Transactional, DashboardsController.Delete)
	router.GET("/dashboards/export", middleware.UseAppAuth, middleware.Transactional, DashboardsController.ExportOrganization)
	router.POST("/dashboards/import", middleware.UseAppAuth, middleware.Transactional, DashboardsController.Import)
	router.POST("/dashboards/import/grafana", middleware.UseAppAuth, middleware.Transactional, DashboardsController.ImportGrafana)
	router.GET("/dashboards/:id/export", middleware.UseAppAuth, middleware.Transactional, DashboardsController.Export)
	router.PUT("/dashboards/:id/apply", middleware.UseAppAuth, middleware.Transactional, DashboardsController.Apply)
	router.DELETE("/dashboards/:id/apply/:projectId", middleware.UseAppAuth, middleware.Transactional, DashboardsController.Unapply)
	router.POST("/dashboards/:id/copy", middleware.UseAppAuth, middleware.Transactional, DashboardsController.Copy)

	router.POST("/dashboards/:id/widgets", middleware.UseAppAuth, middleware.Transactional, DashboardsController.AddWidget)
	router.PUT("/dashboards/:id/widgets/reorder", middleware.UseAppAuth, middleware.Transactional, DashboardsController.ReorderWidgets)
	router.PUT("/dashboards/:id/widgets/:wid", middleware.UseAppAuth, middleware.Transactional, DashboardsController.UpdateWidget)
	router.DELETE("/dashboards/:id/widgets/:wid", middleware.UseAppAuth, middleware.Transactional, DashboardsController.DeleteWidget)
	router.PUT("/dashboards/:id/widgets/:wid/star", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.RequireWriteAccess, middleware.Transactional, DashboardsController.ToggleStar)

	router.PUT("/starred-widgets/reorder", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.RequireWriteAccess, middleware.Transactional, DashboardsController.ReorderStarred)
	router.PUT("/starred-widgets/:id", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.RequireWriteAccess, middleware.Transactional, DashboardsController.UpdateStarredLayout)

	router.GET("/dashboard-templates", middleware.UseAppAuth, middleware.Transactional, DashboardTemplateController.List)
	router.POST("/dashboard-templates/:key/install", middleware.UseAppAuth, middleware.Transactional, DashboardTemplateController.Install)

	router.POST("/endpoints", middleware.UseAppAuth, middleware.RequireProjectAccess, EndpointController.FindAllEndpoints)
	router.POST("/endpoints/grouped", middleware.UseAppAuth, middleware.RequireProjectAccess, EndpointController.FindGroupedByEndpoint)
	router.POST("/endpoints/endpoint", middleware.UseAppAuth, middleware.RequireProjectAccess, EndpointController.FindByEndpoint)
	router.POST("/endpoints/chart", middleware.UseAppAuth, middleware.RequireProjectAccess, EndpointController.GetStackedChart)
	router.GET("/endpoints/slow", middleware.UseAppAuth, middleware.RequireProjectAccess, EndpointController.GetSlowEndpoint)
	router.POST("/endpoints/slow", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.RequireWriteAccess, EndpointController.SetSlowEndpoint)
	router.POST("/endpoints/:endpointId", middleware.UseAppAuth, middleware.RequireProjectAccess, EndpointDetailController.GetEndpointDetail)

	router.POST("/tasks", middleware.UseAppAuth, middleware.RequireProjectAccess, TaskController.FindAllTasks)
	router.POST("/tasks/grouped", middleware.UseAppAuth, middleware.RequireProjectAccess, TaskController.FindGroupedByTaskName)
	router.POST("/tasks/task", middleware.UseAppAuth, middleware.RequireProjectAccess, TaskController.FindByTaskName)
	router.POST("/tasks/:taskId", middleware.UseAppAuth, middleware.RequireProjectAccess, TaskDetailController.GetTaskDetail)

	router.GET("/visitor-paths", middleware.UseAppAuth, middleware.RequireProjectAccess, getVisitorPaths)
	router.GET("/sessions/recording-reasons", middleware.UseAppAuth, middleware.RequireProjectAccess, SessionController.RecordingReasons)
	router.POST("/sessions", middleware.UseAppAuth, middleware.RequireProjectAccess, SessionController.FindAllSessions)
	router.POST("/sessions/:sessionId", middleware.UseAppAuth, middleware.RequireProjectAccess, SessionDetailController.GetSessionDetail)
	router.GET("/sessions/:sessionId/recording", middleware.UseAppAuth, middleware.RequireProjectAccess, SessionDetailController.GetSessionRecording)
	router.GET("/sessions/:sessionId/timeline", middleware.UseAppAuth, middleware.RequireProjectAccess, SessionTimelineController.Timeline)

	router.POST("/profiles/grouped", middleware.UseAppAuth, middleware.RequireProjectAccess, ProfileController.FindGroupedByService)
	router.POST("/profiles/series", middleware.UseAppAuth, middleware.RequireProjectAccess, ProfileController.GetSeries)
	router.POST("/profiles/series/breakdown", middleware.UseAppAuth, middleware.RequireProjectAccess, ProfileController.GetSeriesBreakdown)
	router.POST("/profiles/dimensions", middleware.UseAppAuth, middleware.RequireProjectAccess, ProfileController.DiscoverDimensions)
	router.POST("/profiles/types", middleware.UseAppAuth, middleware.RequireProjectAccess, ProfileController.DiscoverTypes)
	router.POST("/profiles/flamegraph", middleware.UseAppAuth, middleware.RequireProjectAccess, ProfileController.GetFlameGraph)
	router.POST("/profiles/top", middleware.UseAppAuth, middleware.RequireProjectAccess, ProfileController.GetTopFunctions)
	router.POST("/profiles/pprof", middleware.UseAppAuth, middleware.RequireProjectAccess, ProfileController.DownloadPprof)
	router.POST("/profiles/labels", middleware.UseAppAuth, middleware.RequireProjectAccess, ProfileController.DiscoverLabels)

	router.POST("/ai-traces/grouped", middleware.UseAppAuth, middleware.RequireProjectAccess, AiTraceController.FindGroupedByTraceName)
	router.POST("/ai-traces/trace", middleware.UseAppAuth, middleware.RequireProjectAccess, AiTraceController.FindByTraceName)
	router.POST("/ai-traces/:traceId", middleware.UseAppAuth, middleware.RequireProjectAccess, AiTraceController.GetAiTraceDetail)

	router.POST("/ai-conversations/grouped", middleware.UseAppAuth, middleware.RequireProjectAccess, AiTraceController.FindConversations)
	router.POST("/ai-conversations/conversation", middleware.UseAppAuth, middleware.RequireProjectAccess, AiTraceController.GetConversationDetail)
	router.POST("/ai-users/grouped", middleware.UseAppAuth, middleware.RequireProjectAccess, AiTraceController.FindAiUsers)

	router.POST("/distributed-traces/:traceId", middleware.UseAppAuth, DistributedTraceController.GetDistributedTrace)
	router.GET("/otel/spans/:traceId/:spanId", middleware.UseAppAuth, middleware.RequireProjectAccess, GetOtelSpan)
	router.POST("/spans/search", middleware.UseAppAuth, middleware.RequireProjectAccess, SpanExplorerController.Search)
	router.POST("/spans/series", middleware.UseAppAuth, middleware.RequireProjectAccess, SpanExplorerController.Series)
	router.POST("/spans/distribution", middleware.UseAppAuth, middleware.RequireProjectAccess, SpanExplorerController.Distribution)
	router.GET("/spans/traces/:traceId", middleware.UseAppAuth, middleware.RequireProjectAccess, SpanExplorerController.GetTrace)
	router.GET("/spans/traces/:traceId/service-map", middleware.UseAppAuth, middleware.RequireProjectAccess, SpanExplorerController.GetTraceServiceMap)
	router.GET("/spans/traces/:traceId/spans/:spanId/attributes", middleware.UseAppAuth, middleware.RequireProjectAccess, SpanExplorerController.GetSpanAttributes)

	router.POST("/logs", middleware.UseAppAuth, middleware.RequireProjectAccess, LogController.List)
	router.POST("/logs/histogram", middleware.UseAppAuth, middleware.RequireProjectAccess, LogController.Histogram)
	router.POST("/logs/attribute-series", middleware.UseAppAuth, middleware.RequireProjectAccess, LogController.AttributeSeries)
	router.POST("/logs/attribute-distribution", middleware.UseAppAuth, middleware.RequireProjectAccess, LogController.AttributeDistribution)

	router.POST("/exception-stack-traces", middleware.UseAppAuth, middleware.RequireProjectAccess, ExceptionStackTraceController.FindGrouppedExceptionStackTraces)
	router.POST("/exception-stack-traces/archive", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.RequireWriteAccess, ExceptionStackTraceController.ArchiveExceptions)
	router.POST("/exception-stack-traces/unarchive", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.RequireWriteAccess, ExceptionStackTraceController.UnarchiveExceptions)
	router.POST("/exception-stack-traces/by-id/:exceptionId", middleware.UseAppAuth, middleware.RequireProjectAccess, ExceptionStackTraceController.FindById)
	router.POST("/exception-stack-traces/:hash", middleware.UseAppAuth, middleware.RequireProjectAccess, ExceptionStackTraceController.FindByHash)

	// Keep the limiter before Transactional so rejected requests don't open a transaction.
	router.POST("/login", middleware.RateLimitPerIP(10, time.Minute), middleware.BufferAuthBody, middleware.Transactional, AuthController.Login)
	router.POST("/register", middleware.RateLimitPerIP(10, time.Minute), middleware.BufferAuthBody, middleware.Transactional, AuthController.Register)
	router.GET("/me/login-bundle", middleware.UseAppAuth, middleware.Transactional, AuthController.LoginBundle)
	router.GET("/me/invitations", middleware.UseAppAuth, middleware.Transactional, InvitationController.ListMine)
	router.POST("/me/invitations/:id/accept", middleware.UseAppAuth, middleware.Transactional, InvitationController.AcceptMine)
	router.GET("/me/agent-connections", middleware.UseAppAuth, AgentConnectionController.List)
	router.DELETE("/me/agent-connections/:id", middleware.UseAppAuth, middleware.Transactional, AgentConnectionController.Delete)
	router.GET("/me/preferences", middleware.UseAppAuth, middleware.Transactional, UserPreferenceController.Get)
	router.PUT("/me/preferences/span-viewer", middleware.UseAppAuth, middleware.Transactional, UserPreferenceController.PutSpanViewer)
	router.PUT("/me/preferences/language", middleware.UseAppAuth, middleware.Transactional, UserPreferenceController.PutLanguage)

	router.GET("/auth/providers", OAuthController.ListProviders)
	router.GET("/auth/start/:provider", middleware.RateLimitPerIP(20, time.Minute), middleware.Transactional, OAuthController.Begin)
	router.GET("/auth/callback/:provider", middleware.RateLimitPerIP(20, time.Minute), middleware.Transactional, OAuthController.Callback)
	router.POST("/auth/finish-setup", middleware.UseAppAuth, middleware.Transactional, OAuthController.FinishSetup)

	router.Match(postPreflight, "/auth/device/authorize", middleware.OAuthCors, middleware.RateLimitPerIP(10, time.Minute), middleware.BufferAuthBody, DeviceAuthController.Authorize)
	// One shared limiter instance so both token routes draw from the same budget;
	// slightly higher 60/min limit to leave headroom for concurrent device flow polling behind NAT
	tokenRateLimit := middleware.RateLimitOAuthTokenPerIP(60, time.Minute)
	router.Match(postPreflight, "/auth/device/token", middleware.OAuthCors, tokenRateLimit, middleware.BufferAuthBody, DeviceAuthController.Token)
	router.Match(postPreflight, "/auth/token", middleware.OAuthCors, tokenRateLimit, middleware.BufferAuthBody, DeviceAuthController.Token)
	router.Match(postPreflight, "/auth/logout", middleware.OAuthCors, middleware.RateLimitPerIP(20, time.Minute), middleware.BufferAuthBody, DeviceAuthController.Logout)
	router.GET("/device", middleware.UseAppAuth, DeviceAuthController.Lookup)
	router.POST("/device/approve", middleware.UseAppAuth, middleware.Transactional, DeviceAuthController.Approve)
	router.POST("/device/deny", middleware.UseAppAuth, middleware.Transactional, DeviceAuthController.Deny)

	router.Match(postPreflight, "/oauth/register", middleware.OAuthCors, middleware.RateLimitPerIP(10, time.Minute), middleware.BufferAuthBody, middleware.Transactional, OauthAuthorizeController.Register)
	router.GET("/oauth/client", middleware.UseAppAuth, OauthAuthorizeController.Lookup)
	router.POST("/oauth/approve", middleware.UseAppAuth, middleware.Transactional, OauthAuthorizeController.Approve)
	router.POST("/oauth/deny", middleware.UseAppAuth, OauthAuthorizeController.Deny)

	router.POST("/personal-access-tokens", middleware.UseAppAuth, middleware.Transactional, PATController.Create)
	router.GET("/personal-access-tokens", middleware.UseAppAuth, PATController.List)
	router.DELETE("/personal-access-tokens/:id", middleware.UseAppAuth, middleware.Transactional, PATController.Revoke)

	router.POST("/setup-tokens", middleware.UseAppAuth, middleware.RateLimitPerUser(10, time.Hour), middleware.Transactional, SetupTokenController.Create)
	router.GET("/setup/session", middleware.RateLimitPerIP(60, time.Minute), middleware.UseSetupAuth, middleware.Transactional, SetupController.GetSession)
	router.PUT("/setup/plan", middleware.RateLimitPerIP(20, time.Minute), middleware.UseSetupAuth, middleware.Transactional, SetupController.SubmitPlan)
	router.GET("/setup/plan", middleware.RateLimitPerIP(60, time.Minute), middleware.UseSetupAuth, middleware.Transactional, SetupController.GetPlan)
	router.GET("/setup/drafts", middleware.UseAppAuth, middleware.RateLimitPerUser(60, time.Minute), middleware.Transactional, SetupController.ListDraft)
	router.POST("/setup/drafts/:id/approve", middleware.UseAppAuth, middleware.Transactional, SetupController.ApproveDraft)
	router.POST("/setup/drafts/:id/reject", middleware.UseAppAuth, middleware.Transactional, SetupController.RejectDraft)

	// The OAuth discovery documents (/.well-known/oauth-*) are registered on the
	// root engine in cmd/run.go, not here: RFC 8414 / RFC 9728 clients fetch them
	// at the origin root, not under /api.

	if config.Config.CloudMode != "true" {
		router.GET("/has-organizations", middleware.Transactional, AuthController.HasOrganizations)
	}

	// slightly tighter limit since every accepted request sends an email
	router.POST("/forgot-password", middleware.RateLimitPerIP(5, time.Minute), middleware.BufferAuthBody, middleware.Transactional, PasswordResetController.ForgotPassword)
	router.GET("/password-reset/:token", middleware.RateLimitPerIP(30, time.Minute), PasswordResetController.ValidateToken)
	router.POST("/password-reset/:token", middleware.RateLimitPerIP(10, time.Minute), middleware.BufferAuthBody, middleware.Transactional, PasswordResetController.ResetPassword)

	router.POST("/organizations", middleware.UseAppAuth, middleware.Transactional, OrganizationController.Create)
	router.GET("/organizations/:organizationId/settings", middleware.UseAppAuth, middleware.RequireAdminAccess, OrganizationController.GetSettings)
	router.PUT("/organizations/:organizationId/settings", middleware.UseAppAuth, middleware.RequireAdminAccess, middleware.Transactional, OrganizationController.UpdateSettings)
	router.GET("/organizations/:organizationId/members", middleware.UseAppAuth, middleware.RequireAdminAccess, OrganizationController.GetMembers)
	router.PUT("/organizations/:organizationId/agent-access", middleware.UseAppAuth, middleware.RequireAdminAccess, middleware.Transactional, OrganizationController.UpdateAgentAccess)
	router.GET("/organizations/:organizationId/agent-activity", middleware.UseAppAuth, middleware.RequireAdminAccess, middleware.Transactional, OrganizationController.AgentActivity)

	router.PUT("/organizations/:organizationId/members/:userId", middleware.UseAppAuth, middleware.RequireAdminAccess, middleware.Transactional, MemberController.UpdateRole)
	router.DELETE("/organizations/:organizationId/members/:userId", middleware.UseAppAuth, middleware.RequireAdminAccess, middleware.Transactional, MemberController.RemoveMember)
	router.GET("/organizations/:organizationId/members/:userId/project-roles", middleware.UseAppAuth, middleware.RequireAdminAccess, middleware.Transactional, MemberController.GetProjectRoles)
	router.PUT("/organizations/:organizationId/members/:userId/project-roles/:projectId", middleware.UseAppAuth, middleware.RequireAdminAccess, middleware.Transactional, MemberController.UpdateProjectRole)

	router.POST("/organizations/:organizationId/invitations", middleware.UseAppAuth, middleware.RequireAdminAccess, middleware.Transactional, InvitationController.InviteUser)
	router.GET("/organizations/:organizationId/invitations", middleware.UseAppAuth, middleware.RequireAdminAccess, InvitationController.ListInvitations)
	router.DELETE("/organizations/:organizationId/invitations/:id", middleware.UseAppAuth, middleware.RequireAdminAccess, middleware.Transactional, InvitationController.RevokeInvitation)

	router.GET("/invitations/:token", middleware.RateLimitPerIP(30, time.Minute), InvitationController.GetInvitationInfo)
	router.POST("/invitations/:token/accept", middleware.RateLimitPerIP(10, time.Minute), middleware.BufferAuthBody, middleware.Transactional, InvitationController.AcceptInvitation)
	router.POST("/invitations/:token/accept-existing", middleware.UseAppAuth, middleware.Transactional, InvitationController.AcceptExistingUser)

	router.POST("/projects/source-map-token", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.RequireWriteAccess, ProjectController.GenerateSourceMapToken)
	router.POST("/sourcemaps/upload", middleware.UseSourceMapAuth, middleware.UploadAdmission, SourceMapController.Upload)
	router.POST("/symbols/upload", middleware.UseSourceMapAuth, middleware.UploadAdmission, SymbolsController.Upload)

	router.GET("/notification-channels", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.Transactional, NotificationChannelController.List)
	router.POST("/notification-channels", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.RequireWriteAccess, middleware.Transactional, NotificationChannelController.Create)
	router.PUT("/notification-channels/:id", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.RequireWriteAccess, middleware.Transactional, NotificationChannelController.Update)
	router.DELETE("/notification-channels/:id", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.RequireWriteAccess, middleware.Transactional, NotificationChannelController.Delete)
	router.POST("/notification-channels/:id/test", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.RequireWriteAccess, NotificationChannelController.Test)

	router.GET("/notification-rules", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.Transactional, NotificationRuleController.List)
	router.POST("/notification-rules", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.RequireWriteAccess, middleware.Transactional, NotificationRuleController.Create)
	router.PUT("/notification-rules/:id", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.RequireWriteAccess, middleware.Transactional, NotificationRuleController.Update)
	router.DELETE("/notification-rules/:id", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.RequireWriteAccess, middleware.Transactional, NotificationRuleController.Delete)
	router.POST("/notification-rules/:id/toggle", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.RequireWriteAccess, middleware.Transactional, NotificationRuleController.Toggle)
	router.POST("/notification-rules/:id/snooze", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.RequireWriteAccess, middleware.Transactional, NotificationRuleController.Snooze)

	router.POST("/notification-history", middleware.UseAppAuth, middleware.RequireProjectAccess, NotificationHistoryController.List)

	router.GET("/synthetics/checks", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.Transactional, SyntheticCheckController.List)
	router.POST("/synthetics/overview", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.Transactional, SyntheticCheckController.Overview)
	router.POST("/synthetics/checks", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.RequireWriteAccess, middleware.Transactional, SyntheticCheckController.Create)
	router.GET("/synthetics/checks/:id", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.Transactional, SyntheticCheckController.Get)
	router.PUT("/synthetics/checks/:id", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.RequireWriteAccess, middleware.Transactional, SyntheticCheckController.Update)
	router.DELETE("/synthetics/checks/:id", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.RequireWriteAccess, middleware.Transactional, SyntheticCheckController.Delete)
	router.POST("/synthetics/checks/:id/run", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.RequireWriteAccess, middleware.Transactional, SyntheticCheckController.RunNow)
	router.POST("/synthetics/checks/:id/results", middleware.UseAppAuth, middleware.RequireProjectAccess, SyntheticCheckController.Results)
	router.GET("/synthetics/screenshot", middleware.UseAppAuth, middleware.RequireProjectAccess, SyntheticCheckController.Screenshot)
	router.GET("/synthetics/output", middleware.UseAppAuth, middleware.RequireProjectAccess, SyntheticCheckController.Output)
	router.POST("/synthetics/checks/:id/series", middleware.UseAppAuth, middleware.RequireProjectAccess, SyntheticCheckController.Series)
	router.GET("/synthetics/open-count", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.Transactional, SyntheticCheckController.OpenCount)

	router.GET("/slos", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.Transactional, SLOController.List)
	router.POST("/slos", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.RequireWriteAccess, middleware.Transactional, SLOController.Create)
	router.GET("/slos/breached-count", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.Transactional, SLOController.BreachedCount)
	router.POST("/slos/preview", middleware.UseAppAuth, middleware.RequireProjectAccess, SLOController.Preview)
	router.GET("/slos/:id", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.Transactional, SLOController.Get)
	router.PUT("/slos/:id", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.RequireWriteAccess, middleware.Transactional, SLOController.Update)
	router.DELETE("/slos/:id", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.RequireWriteAccess, middleware.Transactional, SLOController.Delete)
	router.POST("/slos/:id/series", middleware.UseAppAuth, middleware.RequireProjectAccess, SLOController.Series)

	// No Transactional on either runner route: Poll holds the request for up
	// to 25s (a held transaction would starve the single-connection SQLite
	// main DB) and Result finalizes through ProcessOutcome, which manages its
	// own transactions.
	router.POST("/runners/poll", middleware.UseRunnerAuth, SyntheticRunnerController.Poll)
	router.POST("/runners/results/:runId", middleware.UseRunnerAuth, SyntheticRunnerController.Result)

	router.GET("/organizations/:organizationId/status-pages", middleware.UseAppAuth, middleware.RequireOrganizationAccess, middleware.Transactional, StatusPageController.List)
	router.POST("/organizations/:organizationId/status-pages", middleware.UseAppAuth, middleware.RequireAdminAccess, middleware.Transactional, StatusPageController.Create)
	router.PUT("/organizations/:organizationId/status-pages/:id", middleware.UseAppAuth, middleware.RequireAdminAccess, middleware.Transactional, StatusPageController.Update)
	router.DELETE("/organizations/:organizationId/status-pages/:id", middleware.UseAppAuth, middleware.RequireAdminAccess, middleware.Transactional, StatusPageController.Delete)
	router.POST("/organizations/:organizationId/status-pages/:id/logo", middleware.UseAppAuth, middleware.RequireAdminAccess, middleware.Transactional, StatusPageController.UploadLogo)

	// Org overview: servers/issues/monitors fan out over per-project telemetry
	// queries, so they deliberately skip Transactional (RequireOrganizationAccess
	// completes its own short transaction before the handler runs); the pure
	// main-DB pages endpoint keeps it.
	router.GET("/organizations/:organizationId/overview/servers", middleware.UseAppAuth, middleware.RequireOrganizationAccess, OrganizationOverviewController.Servers)
	router.POST("/organizations/:organizationId/overview/issues", middleware.UseAppAuth, middleware.RequireOrganizationAccess, OrganizationOverviewController.Issues)
	router.POST("/organizations/:organizationId/overview/pages", middleware.UseAppAuth, middleware.RequireOrganizationAccess, middleware.Transactional, OrganizationOverviewController.Pages)
	router.GET("/organizations/:organizationId/overview/counts", middleware.UseAppAuth, middleware.RequireOrganizationAccess, middleware.Transactional, OrganizationOverviewController.Counts)
	router.POST("/organizations/:organizationId/overview/incidents", middleware.UseAppAuth, middleware.RequireOrganizationAccess, middleware.Transactional, OrganizationOverviewController.Incidents)
	router.GET("/organizations/:organizationId/overview/monitors", middleware.UseAppAuth, middleware.RequireOrganizationAccess, OrganizationOverviewController.Monitors)
	router.POST("/organizations/:organizationId/overview/logs", middleware.UseAppAuth, middleware.RequireOrganizationAccess, OrganizationExploreController.Logs)
	router.POST("/organizations/:organizationId/overview/logs/histogram", middleware.UseAppAuth, middleware.RequireOrganizationAccess, OrganizationExploreController.LogsHistogram)
	router.POST("/organizations/:organizationId/overview/traces", middleware.UseAppAuth, middleware.RequireOrganizationAccess, OrganizationExploreController.Traces)
	router.POST("/organizations/:organizationId/overview/service-map", middleware.UseAppAuth, middleware.RequireOrganizationAccess, OrganizationExploreController.ServiceMap)

	router.GET("/organizations/:organizationId/incidents", middleware.UseAppAuth, middleware.RequireOrganizationAccess, middleware.Transactional, IncidentController.List)
	router.GET("/organizations/:organizationId/incidents/:incidentId/updates", middleware.UseAppAuth, middleware.RequireOrganizationAccess, middleware.Transactional, IncidentController.ListUpdates)
	router.GET("/organizations/:organizationId/status-pages/:id/incidents", middleware.UseAppAuth, middleware.RequireOrganizationAccess, middleware.Transactional, IncidentController.ListForStatusPage)
	router.POST("/organizations/:organizationId/status-pages/:id/incidents", middleware.UseAppAuth, middleware.RequireAdminAccess, middleware.Transactional, IncidentController.Create)
	router.PUT("/organizations/:organizationId/incidents/:incidentId", middleware.UseAppAuth, middleware.RequireAdminAccess, middleware.Transactional, IncidentController.Update)
	router.DELETE("/organizations/:organizationId/incidents/:incidentId", middleware.UseAppAuth, middleware.RequireAdminAccess, middleware.Transactional, IncidentController.Delete)
	router.POST("/organizations/:organizationId/incidents/:incidentId/updates", middleware.UseAppAuth, middleware.RequireAdminAccess, middleware.Transactional, IncidentController.CreateUpdate)
	router.DELETE("/organizations/:organizationId/incidents/:incidentId/updates/:updateId", middleware.UseAppAuth, middleware.RequireAdminAccess, middleware.Transactional, IncidentController.DeleteUpdate)

	router.GET("/post-mortems", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.Transactional, PostMortemController.List)
	router.GET("/post-mortems/:id", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.Transactional, PostMortemController.Get)
	router.GET("/post-mortems/:id/activity", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.Transactional, PostMortemController.Activity)
	router.POST("/post-mortems", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.RequireWriteAccess, middleware.Transactional, PostMortemController.Create)
	router.PUT("/post-mortems/:id", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.RequireWriteAccess, middleware.Transactional, PostMortemController.Update)
	router.DELETE("/post-mortems/:id", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.RequireWriteAccess, middleware.Transactional, PostMortemController.Delete)

	router.GET("/sdk-config/rules", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.Transactional, SdkConfigController.ListRules)
	router.POST("/sdk-config/rules", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.RequireWriteAccess, middleware.Transactional, SdkConfigController.CreateRule)
	router.PUT("/sdk-config/rules/reorder", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.RequireWriteAccess, middleware.Transactional, SdkConfigController.ReorderRules)
	router.PUT("/sdk-config/rules/:id", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.RequireWriteAccess, middleware.Transactional, SdkConfigController.UpdateRule)
	router.DELETE("/sdk-config/rules/:id", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.RequireWriteAccess, middleware.Transactional, SdkConfigController.DeleteRule)
	router.GET("/saved-filters", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.Transactional, SavedFilterController.List)
	router.POST("/saved-filters", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.Transactional, SavedFilterController.Create)
	router.PUT("/saved-filters/:id", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.Transactional, SavedFilterController.Update)
	router.DELETE("/saved-filters/:id", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.Transactional, SavedFilterController.Delete)
	router.POST("/sdk-config/preview", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.Transactional, SdkConfigController.Preview)
	router.GET("/sdk-config/captures", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.Transactional, SdkConfigController.ListCaptures)
	router.POST("/sdk-config/captures", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.RequireWriteAccess, middleware.Transactional, SdkConfigController.CreateCapture)
	router.DELETE("/sdk-config/captures/:id", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.RequireWriteAccess, middleware.Transactional, SdkConfigController.CancelCapture)
	// Anonymous, rate-limited, cached ~30s per slug; no Transactional (it
	// reads main DB + telemetry through its own short transactions).
	router.GET("/status/:slug", middleware.RateLimitPerIP(30, time.Minute), StatusPageController.Public)
	router.GET("/status/:slug/logo", middleware.RateLimitPerIP(60, time.Minute), StatusPageController.PublicLogo)

	router.GET("/organizations/:organizationId/teams", middleware.UseAppAuth, middleware.RequireOrganizationAccess, middleware.Transactional, TeamController.List)
	router.POST("/organizations/:organizationId/teams", middleware.UseAppAuth, middleware.RequireAdminAccess, middleware.Transactional, TeamController.Create)
	router.PUT("/organizations/:organizationId/teams/:teamId", middleware.UseAppAuth, middleware.RequireAdminAccess, middleware.Transactional, TeamController.Update)
	router.DELETE("/organizations/:organizationId/teams/:teamId", middleware.UseAppAuth, middleware.RequireAdminAccess, middleware.Transactional, TeamController.Delete)
	router.PUT("/organizations/:organizationId/teams/:teamId/members", middleware.UseAppAuth, middleware.RequireAdminAccess, middleware.Transactional, TeamController.SetMembers)
	router.PUT("/organizations/:organizationId/teams/:teamId/projects", middleware.UseAppAuth, middleware.RequireAdminAccess, middleware.Transactional, TeamController.SetProjects)

	router.GET("/organizations/:organizationId/schedules", middleware.UseAppAuth, middleware.RequireOrganizationAccess, middleware.Transactional, OncallController.ListSchedules)
	router.POST("/organizations/:organizationId/schedules", middleware.UseAppAuth, middleware.RequireAdminAccess, middleware.Transactional, OncallController.CreateSchedule)
	router.GET("/organizations/:organizationId/schedules/:scheduleId", middleware.UseAppAuth, middleware.RequireOrganizationAccess, middleware.Transactional, OncallController.GetSchedule)
	router.PUT("/organizations/:organizationId/schedules/:scheduleId", middleware.UseAppAuth, middleware.RequireAdminAccess, middleware.Transactional, OncallController.UpdateSchedule)
	router.DELETE("/organizations/:organizationId/schedules/:scheduleId", middleware.UseAppAuth, middleware.RequireAdminAccess, middleware.Transactional, OncallController.DeleteSchedule)
	router.GET("/organizations/:organizationId/schedules/:scheduleId/timeline", middleware.UseAppAuth, middleware.RequireOrganizationAccess, middleware.Transactional, OncallController.Timeline)
	router.POST("/organizations/:organizationId/schedules/:scheduleId/overrides", middleware.UseAppAuth, middleware.RequireOrganizationAccess, middleware.Transactional, OncallController.CreateOverride)
	router.DELETE("/organizations/:organizationId/schedules/:scheduleId/overrides/:overrideId", middleware.UseAppAuth, middleware.RequireOrganizationAccess, middleware.Transactional, OncallController.DeleteOverride)
	router.GET("/organizations/:organizationId/oncall/now", middleware.UseAppAuth, middleware.RequireOrganizationAccess, middleware.Transactional, OncallController.Now)
	router.GET("/oncall/current", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.Transactional, OncallController.Current)

	router.GET("/escalation-policies", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.Transactional, EscalationPolicyController.ListForProject)
	router.GET("/organizations/:organizationId/escalation-policies", middleware.UseAppAuth, middleware.RequireOrganizationAccess, middleware.Transactional, EscalationPolicyController.ListForOrganization)
	router.POST("/organizations/:organizationId/escalation-policies", middleware.UseAppAuth, middleware.RequireAdminAccess, middleware.Transactional, EscalationPolicyController.Create)
	router.PUT("/organizations/:organizationId/escalation-policies/:id", middleware.UseAppAuth, middleware.RequireAdminAccess, middleware.Transactional, EscalationPolicyController.Update)
	router.DELETE("/organizations/:organizationId/escalation-policies/:id", middleware.UseAppAuth, middleware.RequireAdminAccess, middleware.Transactional, EscalationPolicyController.Delete)

	router.POST("/pages", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.Transactional, PageController.List)
	router.POST("/pages/for-issues", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.Transactional, PageController.UnresolvedForIssues)
	router.POST("/pages/bulk-acknowledge", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.Transactional, PageController.BulkAcknowledge)
	router.POST("/pages/bulk-resolve", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.Transactional, PageController.BulkResolve)
	router.GET("/pages/open-count", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.Transactional, PageController.OpenCount)
	router.GET("/pages/:id", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.Transactional, PageController.Get)
	router.POST("/pages/:id/acknowledge", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.Transactional, PageController.Acknowledge)
	router.POST("/pages/:id/resolve", middleware.UseAppAuth, middleware.RequireProjectAccess, middleware.Transactional, PageController.Resolve)

	router.GET("/contact-methods", middleware.UseAppAuth, middleware.Transactional, ContactMethodController.List)
	router.POST("/contact-methods", middleware.UseAppAuth, middleware.RateLimitPerUser(20, 10*time.Minute), middleware.Transactional, ContactMethodController.Create)
	router.PUT("/contact-methods/:id", middleware.UseAppAuth, middleware.RateLimitPerUser(30, 10*time.Minute), middleware.Transactional, ContactMethodController.Update)
	router.DELETE("/contact-methods/:id", middleware.UseAppAuth, middleware.Transactional, ContactMethodController.Delete)
	// Rate limited like the mutating routes: a contact method can point at any
	// address/number/webhook, so an uncapped test button is an outbound relay.
	router.POST("/contact-methods/:id/test", middleware.UseAppAuth, middleware.RateLimitPerUser(10, 10*time.Minute), ContactMethodController.Test)
	// No Transactional: Verify answers 422 for a wrong code, and the consumed
	// attempt must still commit, so it manages its own transactions (the same
	// reason the OAuth grant endpoints do).
	router.POST("/contact-methods/:id/verify", middleware.UseAppAuth, middleware.RateLimitPerUser(10, time.Minute), ContactMethodController.Verify)
	router.POST("/contact-methods/:id/resend-code", middleware.UseAppAuth, middleware.RateLimitPerUser(3, 5*time.Minute), middleware.Transactional, ContactMethodController.ResendCode)

	router.GET("/user-notification-rules", middleware.UseAppAuth, middleware.Transactional, UserNotificationRuleController.Get)
	router.PUT("/user-notification-rules", middleware.UseAppAuth, middleware.Transactional, UserNotificationRuleController.Put)

	router.GET("/ack/:token", middleware.RateLimitPerIP(30, time.Minute), middleware.Transactional, AckController.Get)
	router.POST("/ack/:token", middleware.RateLimitPerIP(10, time.Minute), middleware.Transactional, AckController.Acknowledge)

	for _, register := range ExtensionRoutes {
		register(router)
	}
}
