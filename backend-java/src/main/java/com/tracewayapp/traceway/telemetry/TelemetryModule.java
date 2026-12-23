package com.tracewayapp.traceway.telemetry;

import com.tracewayapp.traceway.app.App;
import com.tracewayapp.traceway.app.Module;
import com.tracewayapp.traceway.app.Stub;
import com.tracewayapp.traceway.auth.Access;
import com.tracewayapp.traceway.auth.AppAuth;
import com.tracewayapp.traceway.auth.ServiceAuth;
import com.tracewayapp.traceway.http.Router;

/**
 * The telemetry domain. Routes are registered exactly as {@code controllers/routes.go} registers them (same paths, same
 * middleware chains); {@code Stub.todo} marks a handler not ported yet.
 */
public final class TelemetryModule implements Module {
    @Override
    public String name() {
        return "telemetry";
    }

    @Override
    public void routes(App app, Router.Group api, Router.Group root) {
        api.get("/health/deep", ServiceAuth.useHealthDeepToken(app.config()), Stub.todo("HealthDeepController.Get"));
        api.post("/stats", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("MetricRecordController.FindHomepageStats"));
        api.get("/dashboard", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("DashboardController.GetDashboard"));
        api.get("/dashboard/overview", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("DashboardController.GetDashboardOverview"));
        api.post("/endpoints", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("EndpointController.FindAllEndpoints"));
        api.post("/endpoints/grouped", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("EndpointController.FindGroupedByEndpoint"));
        api.post("/endpoints/endpoint", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("EndpointController.FindByEndpoint"));
        api.post("/endpoints/chart", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("EndpointController.GetStackedChart"));
        api.get("/endpoints/slow", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("EndpointController.GetSlowEndpoint"));
        api.post("/endpoints/slow", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Stub.todo("EndpointController.SetSlowEndpoint"));
        api.post("/endpoints/:endpointId", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("EndpointDetailController.GetEndpointDetail"));
        api.post("/tasks", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("TaskController.FindAllTasks"));
        api.post("/tasks/grouped", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("TaskController.FindGroupedByTaskName"));
        api.post("/tasks/task", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("TaskController.FindByTaskName"));
        api.post("/tasks/:taskId", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("TaskDetailController.GetTaskDetail"));
        api.get("/visitor-paths", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("getVisitorPaths"));
        api.get("/sessions/recording-reasons", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("SessionController.RecordingReasons"));
        api.post("/sessions", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("SessionController.FindAllSessions"));
        api.post("/sessions/:sessionId", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("SessionDetailController.GetSessionDetail"));
        api.get("/sessions/:sessionId/recording", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("SessionDetailController.GetSessionRecording"));
        api.get("/sessions/:sessionId/timeline", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("SessionTimelineController.Timeline"));
        api.post("/profiles/grouped", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("ProfileController.FindGroupedByService"));
        api.post("/profiles/series", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("ProfileController.GetSeries"));
        api.post("/profiles/series/breakdown", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("ProfileController.GetSeriesBreakdown"));
        api.post("/profiles/dimensions", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("ProfileController.DiscoverDimensions"));
        api.post("/profiles/types", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("ProfileController.DiscoverTypes"));
        api.post("/profiles/flamegraph", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("ProfileController.GetFlameGraph"));
        api.post("/profiles/top", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("ProfileController.GetTopFunctions"));
        api.post("/profiles/pprof", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("ProfileController.DownloadPprof"));
        api.post("/profiles/labels", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("ProfileController.DiscoverLabels"));
        api.post("/ai-traces/grouped", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("AiTraceController.FindGroupedByTraceName"));
        api.post("/ai-traces/trace", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("AiTraceController.FindByTraceName"));
        api.post("/ai-traces/:traceId", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("AiTraceController.GetAiTraceDetail"));
        api.post("/ai-conversations/grouped", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("AiTraceController.FindConversations"));
        api.post("/ai-conversations/conversation", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("AiTraceController.GetConversationDetail"));
        api.post("/ai-users/grouped", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("AiTraceController.FindAiUsers"));
        api.post("/distributed-traces/:traceId", AppAuth.USE_APP_AUTH, Stub.todo("DistributedTraceController.GetDistributedTrace"));
        api.get("/otel/spans/:traceId/:spanId", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("GetOtelSpan"));
        api.post("/spans/search", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("SpanExplorerController.Search"));
        api.post("/spans/series", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("SpanExplorerController.Series"));
        api.post("/spans/distribution", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("SpanExplorerController.Distribution"));
        api.get("/spans/traces/:traceId", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("SpanExplorerController.GetTrace"));
        api.get("/spans/traces/:traceId/spans/:spanId/attributes", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("SpanExplorerController.GetSpanAttributes"));
        api.post("/logs", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("LogController.List"));
        api.post("/logs/histogram", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("LogController.Histogram"));
        api.post("/logs/attribute-series", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("LogController.AttributeSeries"));
        api.post("/logs/attribute-distribution", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("LogController.AttributeDistribution"));
        api.post("/exception-stack-traces", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("ExceptionStackTraceController.FindGrouppedExceptionStackTraces"));
        api.post("/exception-stack-traces/archive", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Stub.todo("ExceptionStackTraceController.ArchiveExceptions"));
        api.post("/exception-stack-traces/unarchive", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Stub.todo("ExceptionStackTraceController.UnarchiveExceptions"));
        api.post("/exception-stack-traces/by-id/:exceptionId", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("ExceptionStackTraceController.FindById"));
        api.post("/exception-stack-traces/:hash", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("ExceptionStackTraceController.FindByHash"));
    }
}
