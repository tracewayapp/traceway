package com.tracewayapp.traceway.monitors;

import com.tracewayapp.traceway.app.App;
import com.tracewayapp.traceway.app.Module;
import com.tracewayapp.traceway.auth.Access;
import com.tracewayapp.traceway.auth.AppAuth;
import com.tracewayapp.traceway.http.Router;
import com.tracewayapp.traceway.middleware.RateLimit;
import com.tracewayapp.traceway.middleware.Transactional;
import com.tracewayapp.traceway.monitors.api.IncidentController;
import com.tracewayapp.traceway.monitors.api.PostMortemController;
import com.tracewayapp.traceway.monitors.api.StatusPageController;
import com.tracewayapp.traceway.monitors.api.SyntheticCheckController;
import com.tracewayapp.traceway.monitors.api.SyntheticRunnerController;
import com.tracewayapp.traceway.monitors.engine.Synthetics;
import com.tracewayapp.traceway.monitors.store.*;
import com.tracewayapp.traceway.telemetry.overview.OrganizationOverviewController;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Duration;

/**
 * The monitors domain. Routes are registered exactly as {@code controllers/routes.go} registers them (same paths, same
 * middleware chains).
 */
@Singleton
public final class MonitorsModule implements Module {
    private final Synthetics synthetics;
    private final AppAuth appAuth;
    private final Access access;
    private final Transactional transactional;
    private final SyntheticCheckController syntheticCheckController;
    private final RunnerAuth runnerAuth;
    private final SyntheticRunnerController syntheticRunnerController;
    private final StatusPageController statusPageController;
    private final IncidentController incidentController;
    private final PostMortemController postMortemController;
    private final OrganizationOverviewController organizationOverviewController;

    @Inject
    MonitorsModule(Synthetics synthetics, AppAuth appAuth, Access access, Transactional transactional,
            SyntheticCheckController syntheticCheckController, RunnerAuth runnerAuth,
            SyntheticRunnerController syntheticRunnerController, StatusPageController statusPageController,
            IncidentController incidentController, PostMortemController postMortemController,
            OrganizationOverviewController organizationOverviewController) {
        this.synthetics = synthetics;
        this.appAuth = appAuth;
        this.access = access;
        this.transactional = transactional;
        this.syntheticCheckController = syntheticCheckController;
        this.runnerAuth = runnerAuth;
        this.syntheticRunnerController = syntheticRunnerController;
        this.statusPageController = statusPageController;
        this.incidentController = incidentController;
        this.postMortemController = postMortemController;
        this.organizationOverviewController = organizationOverviewController;
    }

    @Override
    public String name() {
        return "monitors";
    }

    @Override
    public void start(App app) {
        synthetics.start();
    }

    @Override
    public void stop(App app) {
        synthetics.stop(app.shutdownTimeLeft());
    }

    @Override
    public void routes(App app, Router.Group api, Router.Group root) {
        api.get("/synthetics/checks", appAuth::authenticate, access::requireProject, transactional::handle, syntheticCheckController::list);
        api.post("/synthetics/overview", appAuth::authenticate, access::requireProject, transactional::handle, syntheticCheckController::overview);
        api.post("/synthetics/checks", appAuth::authenticate, access::requireProject, access::requireWrite, transactional::handle, syntheticCheckController::create);
        api.get("/synthetics/checks/:id", appAuth::authenticate, access::requireProject, transactional::handle, syntheticCheckController::get);
        api.put("/synthetics/checks/:id", appAuth::authenticate, access::requireProject, access::requireWrite, transactional::handle, syntheticCheckController::update);
        api.delete("/synthetics/checks/:id", appAuth::authenticate, access::requireProject, access::requireWrite, transactional::handle, syntheticCheckController::delete);
        api.post("/synthetics/checks/:id/run", appAuth::authenticate, access::requireProject, access::requireWrite, transactional::handle, syntheticCheckController::runNow);
        api.post("/synthetics/checks/:id/results", appAuth::authenticate, access::requireProject, syntheticCheckController::results);
        api.get("/synthetics/screenshot", appAuth::authenticate, access::requireProject, syntheticCheckController::screenshot);
        api.get("/synthetics/output", appAuth::authenticate, access::requireProject, syntheticCheckController::output);
        api.post("/synthetics/checks/:id/series", appAuth::authenticate, access::requireProject, syntheticCheckController::series);
        api.get("/synthetics/open-count", appAuth::authenticate, access::requireProject, transactional::handle, syntheticCheckController::openCount);
        api.post("/runners/poll", runnerAuth, syntheticRunnerController::poll);
        api.post("/runners/results/:runId", runnerAuth, syntheticRunnerController::result);
        api.get("/organizations/:organizationId/status-pages", appAuth::authenticate, access::requireOrganization, transactional::handle, statusPageController::list);
        api.post("/organizations/:organizationId/status-pages", appAuth::authenticate, access::requireAdmin, transactional::handle, statusPageController::create);
        api.put("/organizations/:organizationId/status-pages/:id", appAuth::authenticate, access::requireAdmin, transactional::handle, statusPageController::update);
        api.delete("/organizations/:organizationId/status-pages/:id", appAuth::authenticate, access::requireAdmin, transactional::handle, statusPageController::delete);
        api.post("/organizations/:organizationId/status-pages/:id/logo", appAuth::authenticate, access::requireAdmin, transactional::handle, statusPageController::uploadLogo);
        api.get("/organizations/:organizationId/overview/servers", appAuth::authenticate, access::requireOrganization, organizationOverviewController::servers);
        api.post("/organizations/:organizationId/overview/issues", appAuth::authenticate, access::requireOrganization, organizationOverviewController::issues);
        api.post("/organizations/:organizationId/overview/pages", appAuth::authenticate, access::requireOrganization, transactional::handle, organizationOverviewController::pages);
        api.get("/organizations/:organizationId/overview/counts", appAuth::authenticate, access::requireOrganization, transactional::handle, organizationOverviewController::counts);
        api.post("/organizations/:organizationId/overview/incidents", appAuth::authenticate, access::requireOrganization, transactional::handle, organizationOverviewController::incidents);
        api.get("/organizations/:organizationId/overview/monitors", appAuth::authenticate, access::requireOrganization, organizationOverviewController::monitors);
        api.get("/organizations/:organizationId/incidents", appAuth::authenticate, access::requireOrganization, transactional::handle, incidentController::list);
        api.get("/organizations/:organizationId/incidents/:incidentId/updates", appAuth::authenticate, access::requireOrganization, transactional::handle, incidentController::listUpdates);
        api.get("/organizations/:organizationId/status-pages/:id/incidents", appAuth::authenticate, access::requireOrganization, transactional::handle, incidentController::listForStatusPage);
        api.post("/organizations/:organizationId/status-pages/:id/incidents", appAuth::authenticate, access::requireAdmin, transactional::handle, incidentController::create);
        api.put("/organizations/:organizationId/incidents/:incidentId", appAuth::authenticate, access::requireAdmin, transactional::handle, incidentController::update);
        api.delete("/organizations/:organizationId/incidents/:incidentId", appAuth::authenticate, access::requireAdmin, transactional::handle, incidentController::delete);
        api.post("/organizations/:organizationId/incidents/:incidentId/updates", appAuth::authenticate, access::requireAdmin, transactional::handle, incidentController::createUpdate);
        api.delete("/organizations/:organizationId/incidents/:incidentId/updates/:updateId", appAuth::authenticate, access::requireAdmin, transactional::handle, incidentController::deleteUpdate);
        api.get("/post-mortems", appAuth::authenticate, access::requireProject, transactional::handle, postMortemController::list);
        api.get("/post-mortems/:id", appAuth::authenticate, access::requireProject, transactional::handle, postMortemController::get);
        api.get("/post-mortems/:id/activity", appAuth::authenticate, access::requireProject, transactional::handle, postMortemController::activity);
        api.post("/post-mortems", appAuth::authenticate, access::requireProject, access::requireWrite, transactional::handle, postMortemController::create);
        api.put("/post-mortems/:id", appAuth::authenticate, access::requireProject, access::requireWrite, transactional::handle, postMortemController::update);
        api.delete("/post-mortems/:id", appAuth::authenticate, access::requireProject, access::requireWrite, transactional::handle, postMortemController::delete);
        api.get("/status/:slug", RateLimit.perIp(30, Duration.ofMinutes(1)), statusPageController::show);
        api.get("/status/:slug/logo", RateLimit.perIp(60, Duration.ofMinutes(1)), statusPageController::showLogo);
    }
}
