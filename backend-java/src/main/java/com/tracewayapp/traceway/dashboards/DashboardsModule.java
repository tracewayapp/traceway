package com.tracewayapp.traceway.dashboards;

import com.tracewayapp.traceway.app.App;
import com.tracewayapp.traceway.app.Module;
import com.tracewayapp.traceway.auth.Access;
import com.tracewayapp.traceway.auth.AppAuth;
import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.dashboards.backfill.DashboardBackfills;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.http.Refusal;
import com.tracewayapp.traceway.http.Router;
import com.tracewayapp.traceway.metrics.SavedFilterRepository;
import com.tracewayapp.traceway.metrics.SqlSavedFilterRepository;
import com.tracewayapp.traceway.middleware.RateLimit;
import com.tracewayapp.traceway.middleware.Transactional;
import com.tracewayapp.traceway.projects.ProjectHooks;
import com.tracewayapp.traceway.slo.Slos;
import com.tracewayapp.traceway.telemetry.read.ClickHouseHistogramReads;
import com.tracewayapp.traceway.telemetry.read.EmbeddedDialect;
import com.tracewayapp.traceway.telemetry.read.EmbeddedHistogramReads;
import com.tracewayapp.traceway.telemetry.read.HistogramReads;
import java.time.Duration;

/** Dashboards, their templates and share links, saved filters, the metric reads that fill widgets, and SLOs. */
public final class DashboardsModule implements Module {
    @Override
    public String name() {
        return "dashboards";
    }

    @Override
    public void init(App app) {
        Repositories.register(DashboardRepository.class, new SqlDashboardRepository());
        Repositories.register(DashboardTemplateRepository.class, new SqlDashboardTemplateRepository());
        Repositories.register(SavedFilterRepository.class, new SqlSavedFilterRepository());
        if (Db.storage() != Storage.PGCH) {
            Repositories.register(HistogramReads.class, new EmbeddedHistogramReads(EmbeddedDialect.of(Db.storage())));
        } else {
            Repositories.register(HistogramReads.class, new ClickHouseHistogramReads());
        }
        ProjectHooks.addAfterInsert(TemplateInstaller::ensureBrowserDefault);
        ProjectHooks.addPopulateDashboards(TemplateInstaller::populateDefaults);
        Slos.init(app.config());
    }

    @Override
    public void start(App app) {
        Slos.start();
    }

    @Override
    public void stop(App app) {
        Slos.stop();
    }

    @Override
    public void migrated(App app) throws Exception {
        DashboardBackfills.run();
    }

    @Override
    public void routes(App app, Router.Group api, Router.Group root) {
        api.get("/dashboards", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Transactional.TRANSACTIONAL, Refusal.answering(DashboardController::list));
        api.post("/dashboards", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, Refusal.answering(DashboardController::create));
        api.get("/dashboards/library", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, Refusal.answering(DashboardController::library));
        api.post("/dashboards/populate-defaults", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, Refusal.answering(TemplateController::populateDefaults));
        api.get("/dashboards/starred", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Transactional.TRANSACTIONAL, Refusal.answering(StarController::list));
        api.put("/dashboards/reorder", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, Refusal.answering(DashboardController::reorder));
        api.post("/dashboards/:id/embed-token", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, Refusal.answering(EmbedController::createToken));
        api.get("/embedded-dashboards/:uuid", RateLimit.perIp(60, Duration.ofMinutes(1)), Refusal.answering(EmbedController::dashboard));
        api.get("/embedded-dashboards/:uuid/widgets/:wid", RateLimit.perIp(600, Duration.ofMinutes(1)), Refusal.answering(EmbedController::widget));
        api.get("/dashboards/:id", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, Refusal.answering(DashboardController::get));
        api.put("/dashboards/:id", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, Refusal.answering(DashboardController::update));
        api.delete("/dashboards/:id", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, Refusal.answering(DashboardController::delete));
        api.get("/dashboards/export", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, Refusal.answering(TransferController::exportOrganization));
        api.post("/dashboards/import", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, Refusal.answering(TransferController::importDashboards));
        api.post("/dashboards/import/grafana", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, Refusal.answering(TransferController::importGrafana));
        api.get("/dashboards/:id/export", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, Refusal.answering(TransferController::export));
        api.put("/dashboards/:id/apply", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, Refusal.answering(DashboardController::apply));
        api.delete("/dashboards/:id/apply/:projectId", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, Refusal.answering(DashboardController::unapply));
        api.post("/dashboards/:id/copy", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, Refusal.answering(DashboardController::copy));
        api.post("/dashboards/:id/widgets", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, Refusal.answering(WidgetController::add));
        api.put("/dashboards/:id/widgets/reorder", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, Refusal.answering(WidgetController::reorder));
        api.put("/dashboards/:id/widgets/:wid", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, Refusal.answering(WidgetController::update));
        api.delete("/dashboards/:id/widgets/:wid", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, Refusal.answering(WidgetController::delete));
        api.put("/dashboards/:id/widgets/:wid/star", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, Refusal.answering(StarController::toggle));
        api.put("/starred-widgets/reorder", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, Refusal.answering(StarController::reorder));
        api.put("/starred-widgets/:id", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, Refusal.answering(StarController::updateLayout));
        api.get("/dashboard-templates", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, Refusal.answering(TemplateController::list));
        api.post("/dashboard-templates/:key/install", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, Refusal.answering(TemplateController::install));
    }
}
