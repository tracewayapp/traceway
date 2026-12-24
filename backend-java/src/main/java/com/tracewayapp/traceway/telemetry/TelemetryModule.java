package com.tracewayapp.traceway.telemetry;

import com.tracewayapp.traceway.app.App;
import com.tracewayapp.traceway.app.Module;
import com.tracewayapp.traceway.auth.Access;
import com.tracewayapp.traceway.auth.AppAuth;
import com.tracewayapp.traceway.http.Router;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

/**
 * The telemetry domain. Routes are registered exactly as {@code controllers/routes.go} registers them (same paths, same
 * middleware chains).
 */
@Singleton
public final class TelemetryModule implements Module {
    private final AppAuth appAuth;
    private final Access access;
    private final HomeController homeController;
    private final EndpointController endpointController;
    private final TaskController taskController;
    private final SessionController sessionController;
    private final SessionTimelineController sessionTimelineController;
    private final ProfileController profileController;
    private final AiTraceController aiTraceController;
    private final DistributedTraceController distributedTraceController;
    private final SpanController spanController;
    private final LogController logController;
    private final IssueController issueController;
    private final VisitorPathsController visitorPathsController;

    @Inject
    TelemetryModule(AppAuth appAuth, Access access, HomeController homeController, EndpointController endpointController,
            TaskController taskController, SessionController sessionController,
            SessionTimelineController sessionTimelineController, ProfileController profileController,
            AiTraceController aiTraceController, DistributedTraceController distributedTraceController,
            SpanController spanController, LogController logController, IssueController issueController,
            VisitorPathsController visitorPathsController) {
        this.appAuth = appAuth;
        this.access = access;
        this.homeController = homeController;
        this.endpointController = endpointController;
        this.taskController = taskController;
        this.sessionController = sessionController;
        this.sessionTimelineController = sessionTimelineController;
        this.profileController = profileController;
        this.aiTraceController = aiTraceController;
        this.distributedTraceController = distributedTraceController;
        this.spanController = spanController;
        this.logController = logController;
        this.issueController = issueController;
        this.visitorPathsController = visitorPathsController;
    }

    @Override
    public String name() {
        return "telemetry";
    }

    @Override
    public void routes(App app, Router.Group api, Router.Group root) {
        api.post("/stats", appAuth::authenticate, access::requireProject, homeController::stats);
        api.get("/dashboard", appAuth::authenticate, access::requireProject, homeController::metrics);
        api.get("/dashboard/overview", appAuth::authenticate, access::requireProject, homeController::overview);
        api.post("/endpoints", appAuth::authenticate, access::requireProject, endpointController::list);
        api.post("/endpoints/grouped", appAuth::authenticate, access::requireProject, endpointController::grouped);
        api.post("/endpoints/endpoint", appAuth::authenticate, access::requireProject, endpointController::ofEndpoint);
        api.post("/endpoints/chart", appAuth::authenticate, access::requireProject, endpointController::chart);
        api.get("/endpoints/slow", appAuth::authenticate, access::requireProject, endpointController::slowThreshold);
        api.post("/endpoints/slow", appAuth::authenticate, access::requireProject, access::requireWrite, endpointController::setSlowThreshold);
        api.post("/endpoints/:endpointId", appAuth::authenticate, access::requireProject, endpointController::detail);
        api.post("/tasks", appAuth::authenticate, access::requireProject, taskController::list);
        api.post("/tasks/grouped", appAuth::authenticate, access::requireProject, taskController::grouped);
        api.post("/tasks/task", appAuth::authenticate, access::requireProject, taskController::ofTask);
        api.post("/tasks/:taskId", appAuth::authenticate, access::requireProject, taskController::detail);
        api.get("/visitor-paths", appAuth::authenticate, access::requireProject, visitorPathsController::get);
        api.get("/sessions/recording-reasons", appAuth::authenticate, access::requireProject, sessionController::recordingReasons);
        api.post("/sessions", appAuth::authenticate, access::requireProject, sessionController::list);
        api.post("/sessions/:sessionId", appAuth::authenticate, access::requireProject, sessionController::detail);
        api.get("/sessions/:sessionId/recording", appAuth::authenticate, access::requireProject, sessionController::recording);
        api.get("/sessions/:sessionId/timeline", appAuth::authenticate, access::requireProject, sessionTimelineController::get);
        api.post("/profiles/grouped", appAuth::authenticate, access::requireProject, profileController::grouped);
        api.post("/profiles/series", appAuth::authenticate, access::requireProject, profileController::series);
        api.post("/profiles/series/breakdown", appAuth::authenticate, access::requireProject, profileController::breakdown);
        api.post("/profiles/dimensions", appAuth::authenticate, access::requireProject, profileController::dimensions);
        api.post("/profiles/types", appAuth::authenticate, access::requireProject, profileController::types);
        api.post("/profiles/flamegraph", appAuth::authenticate, access::requireProject, profileController::flameGraph);
        api.post("/profiles/top", appAuth::authenticate, access::requireProject, profileController::topFunctions);
        api.post("/profiles/pprof", appAuth::authenticate, access::requireProject, profileController::download);
        api.post("/profiles/labels", appAuth::authenticate, access::requireProject, profileController::labels);
        api.post("/ai-traces/grouped", appAuth::authenticate, access::requireProject, aiTraceController::grouped);
        api.post("/ai-traces/trace", appAuth::authenticate, access::requireProject, aiTraceController::ofTraceName);
        api.post("/ai-traces/:traceId", appAuth::authenticate, access::requireProject, aiTraceController::detail);
        api.post("/ai-conversations/grouped", appAuth::authenticate, access::requireProject, aiTraceController::conversations);
        api.post("/ai-conversations/conversation", appAuth::authenticate, access::requireProject, aiTraceController::conversation);
        api.post("/ai-users/grouped", appAuth::authenticate, access::requireProject, aiTraceController::users);
        api.post("/distributed-traces/:traceId", appAuth::authenticate, distributedTraceController::get);
        api.get("/otel/spans/:traceId/:spanId", appAuth::authenticate, access::requireProject, spanController::otlp);
        api.post("/spans/search", appAuth::authenticate, access::requireProject, spanController::search);
        api.post("/spans/series", appAuth::authenticate, access::requireProject, spanController::series);
        api.post("/spans/distribution", appAuth::authenticate, access::requireProject, spanController::distribution);
        api.get("/spans/traces/:traceId", appAuth::authenticate, access::requireProject, spanController::trace);
        api.get("/spans/traces/:traceId/spans/:spanId/attributes", appAuth::authenticate, access::requireProject, spanController::attributes);
        api.post("/logs", appAuth::authenticate, access::requireProject, logController::list);
        api.post("/logs/histogram", appAuth::authenticate, access::requireProject, logController::histogram);
        api.post("/logs/attribute-series", appAuth::authenticate, access::requireProject, logController::attributeSeries);
        api.post("/logs/attribute-distribution", appAuth::authenticate, access::requireProject, logController::attributeDistribution);
        api.post("/exception-stack-traces", appAuth::authenticate, access::requireProject, issueController::grouped);
        api.post("/exception-stack-traces/archive", appAuth::authenticate, access::requireProject, access::requireWrite, issueController::archive);
        api.post("/exception-stack-traces/unarchive", appAuth::authenticate, access::requireProject, access::requireWrite, issueController::unarchive);
        api.post("/exception-stack-traces/by-id/:exceptionId", appAuth::authenticate, access::requireProject, issueController::byId);
        api.post("/exception-stack-traces/:hash", appAuth::authenticate, access::requireProject, issueController::byHash);
    }
}
