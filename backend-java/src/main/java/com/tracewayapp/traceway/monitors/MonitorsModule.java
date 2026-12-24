package com.tracewayapp.traceway.monitors;

import com.tracewayapp.traceway.app.App;
import com.tracewayapp.traceway.app.Module;
import com.tracewayapp.traceway.app.StatusDomains;
import com.tracewayapp.traceway.auth.Access;
import com.tracewayapp.traceway.auth.AppAuth;
import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.http.Router;
import com.tracewayapp.traceway.middleware.RateLimit;
import com.tracewayapp.traceway.middleware.Transactional;
import com.tracewayapp.traceway.monitors.api.IncidentController;
import com.tracewayapp.traceway.monitors.api.PostMortemController;
import com.tracewayapp.traceway.monitors.api.PublicStatusPages;
import com.tracewayapp.traceway.monitors.api.StatusPageController;
import com.tracewayapp.traceway.monitors.api.SyntheticCheckController;
import com.tracewayapp.traceway.monitors.api.SyntheticRunnerController;
import com.tracewayapp.traceway.monitors.engine.Synthetics;
import com.tracewayapp.traceway.monitors.engine.SyntheticsHealth;
import com.tracewayapp.traceway.monitors.engine.SyntheticsSettings;
import com.tracewayapp.traceway.monitors.store.*;
import com.tracewayapp.traceway.telemetry.overview.OrganizationOverviewController;
import com.tracewayapp.traceway.telemetry.read.EmbeddedDialect;
import java.time.Duration;

/**
 * The monitors domain. Routes are registered exactly as {@code controllers/routes.go} registers them (same paths, same
 * middleware chains).
 */
public final class MonitorsModule implements Module {
    private Synthetics synthetics;

    @Override
    public String name() {
        return "monitors";
    }

    @Override
    public void init(App app) {
        Repositories.register(SyntheticCheckRepository.class, new SqlSyntheticCheckRepository());
        Repositories.register(CheckRunRepository.class, new SqlCheckRunRepository());
        Repositories.register(CheckIncidentRepository.class, new SqlCheckIncidentRepository());
        Repositories.register(IncidentUpdateRepository.class, new SqlIncidentUpdateRepository());
        Repositories.register(PostMortemRepository.class, new SqlPostMortemRepository());
        Repositories.register(StatusPageRepository.class, new SqlStatusPageRepository());
        Repositories.register(SyntheticRunnerRepository.class, new SqlSyntheticRunnerRepository());
        if (Db.storage() != Storage.PGCH) {
            Repositories.register(CheckResultRepository.class, new EmbeddedCheckResultRepository(EmbeddedDialect.of(Db.storage())));
        } else {
            Repositories.register(CheckResultRepository.class, new ClickHouseCheckResultRepository());
        }
        synthetics = new Synthetics(SyntheticsSettings.of(app.config()));
        Repositories.register(SyntheticsHealth.class, synthetics);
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
        SyntheticCheckController checks = new SyntheticCheckController(synthetics);
        SyntheticRunnerController runners = new SyntheticRunnerController(synthetics, app);
        PublicStatusPages publicPages = new PublicStatusPages();
        StatusPageController statusPages = new StatusPageController(publicPages, app.config().publicBaseUrl());
        IncidentController incidents = new IncidentController(publicPages);
        PostMortemController postMortems = new PostMortemController();
        RunnerAuth runnerAuth = new RunnerAuth(app.config().syntheticsRunnerSecret);
        StatusDomains.install(statusPages::forHost);

        api.get("/synthetics/checks", AppAuth::authenticate, Access::requireProject, Transactional::handle, checks::list);
        api.post("/synthetics/overview", AppAuth::authenticate, Access::requireProject, Transactional::handle, checks::overview);
        api.post("/synthetics/checks", AppAuth::authenticate, Access::requireProject, Access::requireWrite, Transactional::handle, checks::create);
        api.get("/synthetics/checks/:id", AppAuth::authenticate, Access::requireProject, Transactional::handle, checks::get);
        api.put("/synthetics/checks/:id", AppAuth::authenticate, Access::requireProject, Access::requireWrite, Transactional::handle, checks::update);
        api.delete("/synthetics/checks/:id", AppAuth::authenticate, Access::requireProject, Access::requireWrite, Transactional::handle, checks::delete);
        api.post("/synthetics/checks/:id/run", AppAuth::authenticate, Access::requireProject, Access::requireWrite, Transactional::handle, checks::runNow);
        api.post("/synthetics/checks/:id/results", AppAuth::authenticate, Access::requireProject, checks::results);
        api.get("/synthetics/screenshot", AppAuth::authenticate, Access::requireProject, checks::screenshot);
        api.get("/synthetics/output", AppAuth::authenticate, Access::requireProject, checks::output);
        api.post("/synthetics/checks/:id/series", AppAuth::authenticate, Access::requireProject, checks::series);
        api.get("/synthetics/open-count", AppAuth::authenticate, Access::requireProject, Transactional::handle, checks::openCount);
        api.post("/runners/poll", runnerAuth, runners::poll);
        api.post("/runners/results/:runId", runnerAuth, runners::result);
        api.get("/organizations/:organizationId/status-pages", AppAuth::authenticate, Access::requireOrganization, Transactional::handle, statusPages::list);
        api.post("/organizations/:organizationId/status-pages", AppAuth::authenticate, Access::requireAdmin, Transactional::handle, statusPages::create);
        api.put("/organizations/:organizationId/status-pages/:id", AppAuth::authenticate, Access::requireAdmin, Transactional::handle, statusPages::update);
        api.delete("/organizations/:organizationId/status-pages/:id", AppAuth::authenticate, Access::requireAdmin, Transactional::handle, statusPages::delete);
        api.post("/organizations/:organizationId/status-pages/:id/logo", AppAuth::authenticate, Access::requireAdmin, Transactional::handle, statusPages::uploadLogo);
        api.get("/organizations/:organizationId/overview/servers", AppAuth::authenticate, Access::requireOrganization, OrganizationOverviewController::servers);
        api.post("/organizations/:organizationId/overview/issues", AppAuth::authenticate, Access::requireOrganization, OrganizationOverviewController::issues);
        api.post("/organizations/:organizationId/overview/pages", AppAuth::authenticate, Access::requireOrganization, Transactional::handle, OrganizationOverviewController::pages);
        api.get("/organizations/:organizationId/overview/counts", AppAuth::authenticate, Access::requireOrganization, Transactional::handle, OrganizationOverviewController::counts);
        api.post("/organizations/:organizationId/overview/incidents", AppAuth::authenticate, Access::requireOrganization, Transactional::handle, OrganizationOverviewController::incidents);
        api.get("/organizations/:organizationId/overview/monitors", AppAuth::authenticate, Access::requireOrganization, OrganizationOverviewController::monitors);
        api.get("/organizations/:organizationId/incidents", AppAuth::authenticate, Access::requireOrganization, Transactional::handle, incidents::list);
        api.get("/organizations/:organizationId/incidents/:incidentId/updates", AppAuth::authenticate, Access::requireOrganization, Transactional::handle, incidents::listUpdates);
        api.get("/organizations/:organizationId/status-pages/:id/incidents", AppAuth::authenticate, Access::requireOrganization, Transactional::handle, incidents::listForStatusPage);
        api.post("/organizations/:organizationId/status-pages/:id/incidents", AppAuth::authenticate, Access::requireAdmin, Transactional::handle, incidents::create);
        api.put("/organizations/:organizationId/incidents/:incidentId", AppAuth::authenticate, Access::requireAdmin, Transactional::handle, incidents::update);
        api.delete("/organizations/:organizationId/incidents/:incidentId", AppAuth::authenticate, Access::requireAdmin, Transactional::handle, incidents::delete);
        api.post("/organizations/:organizationId/incidents/:incidentId/updates", AppAuth::authenticate, Access::requireAdmin, Transactional::handle, incidents::createUpdate);
        api.delete("/organizations/:organizationId/incidents/:incidentId/updates/:updateId", AppAuth::authenticate, Access::requireAdmin, Transactional::handle, incidents::deleteUpdate);
        api.get("/post-mortems", AppAuth::authenticate, Access::requireProject, Transactional::handle, postMortems::list);
        api.get("/post-mortems/:id", AppAuth::authenticate, Access::requireProject, Transactional::handle, postMortems::get);
        api.get("/post-mortems/:id/activity", AppAuth::authenticate, Access::requireProject, Transactional::handle, postMortems::activity);
        api.post("/post-mortems", AppAuth::authenticate, Access::requireProject, Access::requireWrite, Transactional::handle, postMortems::create);
        api.put("/post-mortems/:id", AppAuth::authenticate, Access::requireProject, Access::requireWrite, Transactional::handle, postMortems::update);
        api.delete("/post-mortems/:id", AppAuth::authenticate, Access::requireProject, Access::requireWrite, Transactional::handle, postMortems::delete);
        api.get("/status/:slug", RateLimit.perIp(30, Duration.ofMinutes(1)), statusPages::show);
        api.get("/status/:slug/logo", RateLimit.perIp(60, Duration.ofMinutes(1)), statusPages::showLogo);
    }
}
