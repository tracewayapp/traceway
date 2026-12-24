package com.tracewayapp.traceway.telemetry;

import com.tracewayapp.traceway.app.App;
import com.tracewayapp.traceway.app.Module;
import com.tracewayapp.traceway.auth.Access;
import com.tracewayapp.traceway.auth.AppAuth;
import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.http.Router;
import com.tracewayapp.traceway.telemetry.read.ClickHouseAiReads;
import com.tracewayapp.traceway.telemetry.read.ClickHouseEndpointReads;
import com.tracewayapp.traceway.telemetry.read.ClickHouseExceptionReads;
import com.tracewayapp.traceway.telemetry.read.ClickHouseLogReads;
import com.tracewayapp.traceway.telemetry.read.ClickHouseMetricReads;
import com.tracewayapp.traceway.telemetry.read.ClickHouseProfileReads;
import com.tracewayapp.traceway.telemetry.read.ClickHouseSessionReads;
import com.tracewayapp.traceway.telemetry.read.ClickHouseSpanReads;
import com.tracewayapp.traceway.telemetry.read.ClickHouseTaskReads;
import com.tracewayapp.traceway.telemetry.read.AiReads;
import com.tracewayapp.traceway.telemetry.read.EmbeddedAiReads;
import com.tracewayapp.traceway.telemetry.read.EmbeddedDialect;
import com.tracewayapp.traceway.telemetry.read.EmbeddedEndpointReads;
import com.tracewayapp.traceway.telemetry.read.EmbeddedExceptionReads;
import com.tracewayapp.traceway.telemetry.read.EmbeddedLogReads;
import com.tracewayapp.traceway.telemetry.read.EmbeddedMetricReads;
import com.tracewayapp.traceway.telemetry.read.EmbeddedProfileReads;
import com.tracewayapp.traceway.telemetry.read.EmbeddedSessionReads;
import com.tracewayapp.traceway.telemetry.read.EmbeddedSpanReads;
import com.tracewayapp.traceway.telemetry.read.EmbeddedTaskReads;
import com.tracewayapp.traceway.telemetry.read.EndpointReads;
import com.tracewayapp.traceway.telemetry.read.ExceptionReads;
import com.tracewayapp.traceway.telemetry.read.LogReads;
import com.tracewayapp.traceway.telemetry.read.MetricReads;
import com.tracewayapp.traceway.telemetry.read.ProfileReads;
import com.tracewayapp.traceway.telemetry.read.SessionReads;
import com.tracewayapp.traceway.telemetry.read.SpanReads;
import com.tracewayapp.traceway.telemetry.read.TaskReads;

/**
 * The telemetry domain. Routes are registered exactly as {@code controllers/routes.go} registers them (same paths, same
 * middleware chains).
 */
public final class TelemetryModule implements Module {
    @Override
    public String name() {
        return "telemetry";
    }

    @Override
    public void init(App app) {
        if (Db.storage() != Storage.PGCH) {
            EmbeddedDialect dialect = EmbeddedDialect.of(Db.storage());
            Repositories.register(EndpointReads.class, new EmbeddedEndpointReads(dialect));
            Repositories.register(TaskReads.class, new EmbeddedTaskReads(dialect));
            Repositories.register(ExceptionReads.class, new EmbeddedExceptionReads(dialect));
            Repositories.register(AiReads.class, new EmbeddedAiReads(dialect));
            Repositories.register(SessionReads.class, new EmbeddedSessionReads(dialect));
            Repositories.register(SpanReads.class, new EmbeddedSpanReads(dialect));
            Repositories.register(LogReads.class, new EmbeddedLogReads(dialect));
            Repositories.register(MetricReads.class, new EmbeddedMetricReads(dialect));
            Repositories.register(ProfileReads.class, new EmbeddedProfileReads(dialect));
        } else {
            Repositories.register(EndpointReads.class, new ClickHouseEndpointReads());
            Repositories.register(TaskReads.class, new ClickHouseTaskReads());
            Repositories.register(ExceptionReads.class, new ClickHouseExceptionReads());
            Repositories.register(AiReads.class, new ClickHouseAiReads());
            Repositories.register(SessionReads.class, new ClickHouseSessionReads());
            Repositories.register(SpanReads.class, new ClickHouseSpanReads());
            Repositories.register(LogReads.class, new ClickHouseLogReads());
            Repositories.register(MetricReads.class, new ClickHouseMetricReads());
            Repositories.register(ProfileReads.class, new ClickHouseProfileReads());
        }
    }

    @Override
    public void routes(App app, Router.Group api, Router.Group root) {
        api.post("/stats", AppAuth::authenticate, Access::requireProject, HomeController::stats);
        api.get("/dashboard", AppAuth::authenticate, Access::requireProject, HomeController::metrics);
        api.get("/dashboard/overview", AppAuth::authenticate, Access::requireProject, HomeController::overview);
        api.post("/endpoints", AppAuth::authenticate, Access::requireProject, EndpointController::list);
        api.post("/endpoints/grouped", AppAuth::authenticate, Access::requireProject, EndpointController::grouped);
        api.post("/endpoints/endpoint", AppAuth::authenticate, Access::requireProject, EndpointController::ofEndpoint);
        api.post("/endpoints/chart", AppAuth::authenticate, Access::requireProject, EndpointController::chart);
        api.get("/endpoints/slow", AppAuth::authenticate, Access::requireProject, EndpointController::slowThreshold);
        api.post("/endpoints/slow", AppAuth::authenticate, Access::requireProject, Access::requireWrite, EndpointController::setSlowThreshold);
        api.post("/endpoints/:endpointId", AppAuth::authenticate, Access::requireProject, EndpointController::detail);
        api.post("/tasks", AppAuth::authenticate, Access::requireProject, TaskController::list);
        api.post("/tasks/grouped", AppAuth::authenticate, Access::requireProject, TaskController::grouped);
        api.post("/tasks/task", AppAuth::authenticate, Access::requireProject, TaskController::ofTask);
        api.post("/tasks/:taskId", AppAuth::authenticate, Access::requireProject, TaskController::detail);
        api.get("/visitor-paths", AppAuth::authenticate, Access::requireProject, VisitorPathsController::get);
        api.get("/sessions/recording-reasons", AppAuth::authenticate, Access::requireProject, SessionController::recordingReasons);
        api.post("/sessions", AppAuth::authenticate, Access::requireProject, SessionController::list);
        api.post("/sessions/:sessionId", AppAuth::authenticate, Access::requireProject, SessionController::detail);
        api.get("/sessions/:sessionId/recording", AppAuth::authenticate, Access::requireProject, SessionController::recording);
        api.get("/sessions/:sessionId/timeline", AppAuth::authenticate, Access::requireProject, SessionTimelineController::get);
        api.post("/profiles/grouped", AppAuth::authenticate, Access::requireProject, ProfileController::grouped);
        api.post("/profiles/series", AppAuth::authenticate, Access::requireProject, ProfileController::series);
        api.post("/profiles/series/breakdown", AppAuth::authenticate, Access::requireProject, ProfileController::breakdown);
        api.post("/profiles/dimensions", AppAuth::authenticate, Access::requireProject, ProfileController::dimensions);
        api.post("/profiles/types", AppAuth::authenticate, Access::requireProject, ProfileController::types);
        api.post("/profiles/flamegraph", AppAuth::authenticate, Access::requireProject, ProfileController::flameGraph);
        api.post("/profiles/top", AppAuth::authenticate, Access::requireProject, ProfileController::topFunctions);
        api.post("/profiles/pprof", AppAuth::authenticate, Access::requireProject, ProfileController::download);
        api.post("/profiles/labels", AppAuth::authenticate, Access::requireProject, ProfileController::labels);
        api.post("/ai-traces/grouped", AppAuth::authenticate, Access::requireProject, AiTraceController::grouped);
        api.post("/ai-traces/trace", AppAuth::authenticate, Access::requireProject, AiTraceController::ofTraceName);
        api.post("/ai-traces/:traceId", AppAuth::authenticate, Access::requireProject, AiTraceController::detail);
        api.post("/ai-conversations/grouped", AppAuth::authenticate, Access::requireProject, AiTraceController::conversations);
        api.post("/ai-conversations/conversation", AppAuth::authenticate, Access::requireProject, AiTraceController::conversation);
        api.post("/ai-users/grouped", AppAuth::authenticate, Access::requireProject, AiTraceController::users);
        api.post("/distributed-traces/:traceId", AppAuth::authenticate, DistributedTraceController::get);
        api.get("/otel/spans/:traceId/:spanId", AppAuth::authenticate, Access::requireProject, SpanController::otlp);
        api.post("/spans/search", AppAuth::authenticate, Access::requireProject, SpanController::search);
        api.post("/spans/series", AppAuth::authenticate, Access::requireProject, SpanController::series);
        api.post("/spans/distribution", AppAuth::authenticate, Access::requireProject, SpanController::distribution);
        api.get("/spans/traces/:traceId", AppAuth::authenticate, Access::requireProject, SpanController::trace);
        api.get("/spans/traces/:traceId/spans/:spanId/attributes", AppAuth::authenticate, Access::requireProject, SpanController::attributes);
        api.post("/logs", AppAuth::authenticate, Access::requireProject, LogController::list);
        api.post("/logs/histogram", AppAuth::authenticate, Access::requireProject, LogController::histogram);
        api.post("/logs/attribute-series", AppAuth::authenticate, Access::requireProject, LogController::attributeSeries);
        api.post("/logs/attribute-distribution", AppAuth::authenticate, Access::requireProject, LogController::attributeDistribution);
        api.post("/exception-stack-traces", AppAuth::authenticate, Access::requireProject, IssueController::grouped);
        api.post("/exception-stack-traces/archive", AppAuth::authenticate, Access::requireProject, Access::requireWrite, IssueController::archive);
        api.post("/exception-stack-traces/unarchive", AppAuth::authenticate, Access::requireProject, Access::requireWrite, IssueController::unarchive);
        api.post("/exception-stack-traces/by-id/:exceptionId", AppAuth::authenticate, Access::requireProject, IssueController::byId);
        api.post("/exception-stack-traces/:hash", AppAuth::authenticate, Access::requireProject, IssueController::byHash);
    }
}
