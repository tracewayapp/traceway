package com.tracewayapp.traceway.monitors;

import com.tracewayapp.traceway.app.App;
import com.tracewayapp.traceway.app.Module;
import com.tracewayapp.traceway.app.StatusDomains;
import com.tracewayapp.traceway.app.Stub;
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
import static com.tracewayapp.traceway.monitors.api.Refusal.answered;

/**
 * The monitors domain. Routes are registered exactly as {@code controllers/routes.go} registers them (same paths, same
 * middleware chains); {@code Stub.todo} marks a handler not ported yet.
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

        api.get("/synthetics/checks", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Transactional.TRANSACTIONAL, answered(checks::list));
        api.post("/synthetics/overview", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Transactional.TRANSACTIONAL, answered(checks::overview));
        api.post("/synthetics/checks", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, answered(checks::create));
        api.get("/synthetics/checks/:id", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Transactional.TRANSACTIONAL, answered(checks::get));
        api.put("/synthetics/checks/:id", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, answered(checks::update));
        api.delete("/synthetics/checks/:id", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, answered(checks::delete));
        api.post("/synthetics/checks/:id/run", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, answered(checks::runNow));
        api.post("/synthetics/checks/:id/results", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, answered(checks::results));
        api.get("/synthetics/screenshot", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, answered(checks::screenshot));
        api.get("/synthetics/output", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, answered(checks::output));
        api.post("/synthetics/checks/:id/series", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, answered(checks::series));
        api.get("/synthetics/open-count", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Transactional.TRANSACTIONAL, answered(checks::openCount));
        api.post("/runners/poll", runnerAuth, answered(runners::poll));
        api.post("/runners/results/:runId", runnerAuth, answered(runners::result));
        api.get("/organizations/:organizationId/status-pages", AppAuth.USE_APP_AUTH, Access.REQUIRE_ORGANIZATION_ACCESS, Transactional.TRANSACTIONAL, answered(statusPages::list));
        api.post("/organizations/:organizationId/status-pages", AppAuth.USE_APP_AUTH, Access.REQUIRE_ADMIN_ACCESS, Transactional.TRANSACTIONAL, answered(statusPages::create));
        api.put("/organizations/:organizationId/status-pages/:id", AppAuth.USE_APP_AUTH, Access.REQUIRE_ADMIN_ACCESS, Transactional.TRANSACTIONAL, answered(statusPages::update));
        api.delete("/organizations/:organizationId/status-pages/:id", AppAuth.USE_APP_AUTH, Access.REQUIRE_ADMIN_ACCESS, Transactional.TRANSACTIONAL, answered(statusPages::delete));
        api.post("/organizations/:organizationId/status-pages/:id/logo", AppAuth.USE_APP_AUTH, Access.REQUIRE_ADMIN_ACCESS, Transactional.TRANSACTIONAL, answered(statusPages::uploadLogo));
        api.get("/organizations/:organizationId/overview/servers", AppAuth.USE_APP_AUTH, Access.REQUIRE_ORGANIZATION_ACCESS, OrganizationOverviewController::servers);
        api.post("/organizations/:organizationId/overview/issues", AppAuth.USE_APP_AUTH, Access.REQUIRE_ORGANIZATION_ACCESS, OrganizationOverviewController::issues);
        api.post("/organizations/:organizationId/overview/pages", AppAuth.USE_APP_AUTH, Access.REQUIRE_ORGANIZATION_ACCESS, Transactional.TRANSACTIONAL, OrganizationOverviewController::pages);
        api.get("/organizations/:organizationId/overview/counts", AppAuth.USE_APP_AUTH, Access.REQUIRE_ORGANIZATION_ACCESS, Transactional.TRANSACTIONAL, OrganizationOverviewController::counts);
        api.post("/organizations/:organizationId/overview/incidents", AppAuth.USE_APP_AUTH, Access.REQUIRE_ORGANIZATION_ACCESS, Transactional.TRANSACTIONAL, OrganizationOverviewController::incidents);
        api.get("/organizations/:organizationId/overview/monitors", AppAuth.USE_APP_AUTH, Access.REQUIRE_ORGANIZATION_ACCESS, OrganizationOverviewController::monitors);
        api.get("/organizations/:organizationId/incidents", AppAuth.USE_APP_AUTH, Access.REQUIRE_ORGANIZATION_ACCESS, Transactional.TRANSACTIONAL, answered(incidents::list));
        api.get("/organizations/:organizationId/incidents/:incidentId/updates", AppAuth.USE_APP_AUTH, Access.REQUIRE_ORGANIZATION_ACCESS, Transactional.TRANSACTIONAL, answered(incidents::listUpdates));
        api.get("/organizations/:organizationId/status-pages/:id/incidents", AppAuth.USE_APP_AUTH, Access.REQUIRE_ORGANIZATION_ACCESS, Transactional.TRANSACTIONAL, answered(incidents::listForStatusPage));
        api.post("/organizations/:organizationId/status-pages/:id/incidents", AppAuth.USE_APP_AUTH, Access.REQUIRE_ADMIN_ACCESS, Transactional.TRANSACTIONAL, answered(incidents::create));
        api.put("/organizations/:organizationId/incidents/:incidentId", AppAuth.USE_APP_AUTH, Access.REQUIRE_ADMIN_ACCESS, Transactional.TRANSACTIONAL, answered(incidents::update));
        api.delete("/organizations/:organizationId/incidents/:incidentId", AppAuth.USE_APP_AUTH, Access.REQUIRE_ADMIN_ACCESS, Transactional.TRANSACTIONAL, answered(incidents::delete));
        api.post("/organizations/:organizationId/incidents/:incidentId/updates", AppAuth.USE_APP_AUTH, Access.REQUIRE_ADMIN_ACCESS, Transactional.TRANSACTIONAL, answered(incidents::createUpdate));
        api.delete("/organizations/:organizationId/incidents/:incidentId/updates/:updateId", AppAuth.USE_APP_AUTH, Access.REQUIRE_ADMIN_ACCESS, Transactional.TRANSACTIONAL, answered(incidents::deleteUpdate));
        api.get("/post-mortems", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Transactional.TRANSACTIONAL, answered(postMortems::list));
        api.get("/post-mortems/:id", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Transactional.TRANSACTIONAL, answered(postMortems::get));
        api.get("/post-mortems/:id/activity", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Transactional.TRANSACTIONAL, answered(postMortems::activity));
        api.post("/post-mortems", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, answered(postMortems::create));
        api.put("/post-mortems/:id", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, answered(postMortems::update));
        api.delete("/post-mortems/:id", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, answered(postMortems::delete));
        api.get("/status/:slug", RateLimit.perIp(30, Duration.ofMinutes(1)), answered(statusPages::show));
        api.get("/status/:slug/logo", RateLimit.perIp(60, Duration.ofMinutes(1)), answered(statusPages::showLogo));
    }
}
