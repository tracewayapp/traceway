package com.tracewayapp.traceway.telemetry;

import com.tracewayapp.traceway.app.App;
import com.tracewayapp.traceway.app.Module;
import com.tracewayapp.traceway.app.Stub;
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
 * middleware chains); {@code Stub.todo} marks a handler not ported yet.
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
        api.post("/stats", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, HomeController::stats);
        api.get("/dashboard", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, HomeController::metrics);
        api.get("/dashboard/overview", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, HomeController::overview);
        api.post("/endpoints", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, EndpointController::list);
        api.post("/endpoints/grouped", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, EndpointController::grouped);
        api.post("/endpoints/endpoint", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, EndpointController::ofEndpoint);
        api.post("/endpoints/chart", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, EndpointController::chart);
        api.get("/endpoints/slow", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, EndpointController::slowThreshold);
        api.post("/endpoints/slow", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, EndpointController::setSlowThreshold);
        api.post("/endpoints/:endpointId", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, EndpointController::detail);
        api.post("/tasks", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, TaskController::list);
        api.post("/tasks/grouped", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, TaskController::grouped);
        api.post("/tasks/task", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, TaskController::ofTask);
        api.post("/tasks/:taskId", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, TaskController::detail);
        api.get("/visitor-paths", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, VisitorPathsController::get);
        api.get("/sessions/recording-reasons", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, SessionController::recordingReasons);
        api.post("/sessions", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, SessionController::list);
        api.post("/sessions/:sessionId", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, SessionController::detail);
        api.get("/sessions/:sessionId/recording", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, SessionController::recording);
        api.get("/sessions/:sessionId/timeline", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, SessionTimelineController::get);
        api.post("/profiles/grouped", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, ProfileController::grouped);
        api.post("/profiles/series", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, ProfileController::series);
        api.post("/profiles/series/breakdown", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, ProfileController::breakdown);
        api.post("/profiles/dimensions", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, ProfileController::dimensions);
        api.post("/profiles/types", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, ProfileController::types);
        api.post("/profiles/flamegraph", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, ProfileController::flameGraph);
        api.post("/profiles/top", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, ProfileController::topFunctions);
        api.post("/profiles/pprof", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, ProfileController::download);
        api.post("/profiles/labels", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, ProfileController::labels);
        api.post("/ai-traces/grouped", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, AiTraceController::grouped);
        api.post("/ai-traces/trace", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, AiTraceController::ofTraceName);
        api.post("/ai-traces/:traceId", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, AiTraceController::detail);
        api.post("/ai-conversations/grouped", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, AiTraceController::conversations);
        api.post("/ai-conversations/conversation", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, AiTraceController::conversation);
        api.post("/ai-users/grouped", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, AiTraceController::users);
        api.post("/distributed-traces/:traceId", AppAuth.USE_APP_AUTH, DistributedTraceController::get);
        api.get("/otel/spans/:traceId/:spanId", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, SpanController::otlp);
        api.post("/spans/search", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, SpanController::search);
        api.post("/spans/series", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, SpanController::series);
        api.post("/spans/distribution", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, SpanController::distribution);
        api.get("/spans/traces/:traceId", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, SpanController::trace);
        api.get("/spans/traces/:traceId/spans/:spanId/attributes", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, SpanController::attributes);
        api.post("/logs", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, LogController::list);
        api.post("/logs/histogram", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, LogController::histogram);
        api.post("/logs/attribute-series", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, LogController::attributeSeries);
        api.post("/logs/attribute-distribution", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, LogController::attributeDistribution);
        api.post("/exception-stack-traces", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, IssueController::grouped);
        api.post("/exception-stack-traces/archive", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, IssueController::archive);
        api.post("/exception-stack-traces/unarchive", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, IssueController::unarchive);
        api.post("/exception-stack-traces/by-id/:exceptionId", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, IssueController::byId);
        api.post("/exception-stack-traces/:hash", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, IssueController::byHash);
    }
}
