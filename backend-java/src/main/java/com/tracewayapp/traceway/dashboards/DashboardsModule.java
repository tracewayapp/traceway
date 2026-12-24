package com.tracewayapp.traceway.dashboards;

import com.tracewayapp.traceway.app.App;
import com.tracewayapp.traceway.app.Module;
import com.tracewayapp.traceway.auth.Access;
import com.tracewayapp.traceway.auth.AppAuth;
import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.dashboards.backfill.DashboardBackfills;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.Repositories;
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
        api.get("/dashboards", AppAuth::authenticate, Access::requireProject, Transactional::handle, DashboardController::list);
        api.post("/dashboards", AppAuth::authenticate, Transactional::handle, DashboardController::create);
        api.get("/dashboards/library", AppAuth::authenticate, Transactional::handle, DashboardController::library);
        api.post("/dashboards/populate-defaults", AppAuth::authenticate, Access::requireProject, Access::requireWrite, Transactional::handle, TemplateController::populateDefaults);
        api.get("/dashboards/starred", AppAuth::authenticate, Access::requireProject, Transactional::handle, StarController::list);
        api.put("/dashboards/reorder", AppAuth::authenticate, Access::requireProject, Access::requireWrite, Transactional::handle, DashboardController::reorder);
        api.post("/dashboards/:id/embed-token", AppAuth::authenticate, Access::requireProject, Access::requireWrite, Transactional::handle, EmbedController::createToken);
        api.get("/embedded-dashboards/:uuid", RateLimit.perIp(60, Duration.ofMinutes(1)), EmbedController::dashboard);
        api.get("/embedded-dashboards/:uuid/widgets/:wid", RateLimit.perIp(600, Duration.ofMinutes(1)), EmbedController::widget);
        api.get("/dashboards/:id", AppAuth::authenticate, Transactional::handle, DashboardController::get);
        api.put("/dashboards/:id", AppAuth::authenticate, Transactional::handle, DashboardController::update);
        api.delete("/dashboards/:id", AppAuth::authenticate, Transactional::handle, DashboardController::delete);
        api.get("/dashboards/export", AppAuth::authenticate, Transactional::handle, TransferController::exportOrganization);
        api.post("/dashboards/import", AppAuth::authenticate, Transactional::handle, TransferController::importDashboards);
        api.post("/dashboards/import/grafana", AppAuth::authenticate, Transactional::handle, TransferController::importGrafana);
        api.get("/dashboards/:id/export", AppAuth::authenticate, Transactional::handle, TransferController::export);
        api.put("/dashboards/:id/apply", AppAuth::authenticate, Transactional::handle, DashboardController::apply);
        api.delete("/dashboards/:id/apply/:projectId", AppAuth::authenticate, Transactional::handle, DashboardController::unapply);
        api.post("/dashboards/:id/copy", AppAuth::authenticate, Transactional::handle, DashboardController::copy);
        api.post("/dashboards/:id/widgets", AppAuth::authenticate, Transactional::handle, WidgetController::add);
        api.put("/dashboards/:id/widgets/reorder", AppAuth::authenticate, Transactional::handle, WidgetController::reorder);
        api.put("/dashboards/:id/widgets/:wid", AppAuth::authenticate, Transactional::handle, WidgetController::update);
        api.delete("/dashboards/:id/widgets/:wid", AppAuth::authenticate, Transactional::handle, WidgetController::delete);
        api.put("/dashboards/:id/widgets/:wid/star", AppAuth::authenticate, Access::requireProject, Access::requireWrite, Transactional::handle, StarController::toggle);
        api.put("/starred-widgets/reorder", AppAuth::authenticate, Access::requireProject, Access::requireWrite, Transactional::handle, StarController::reorder);
        api.put("/starred-widgets/:id", AppAuth::authenticate, Access::requireProject, Access::requireWrite, Transactional::handle, StarController::updateLayout);
        api.get("/dashboard-templates", AppAuth::authenticate, Transactional::handle, TemplateController::list);
        api.post("/dashboard-templates/:key/install", AppAuth::authenticate, Transactional::handle, TemplateController::install);
    }
}
