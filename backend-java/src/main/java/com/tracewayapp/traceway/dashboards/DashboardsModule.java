package com.tracewayapp.traceway.dashboards;

import com.tracewayapp.traceway.app.App;
import com.tracewayapp.traceway.app.Module;
import com.tracewayapp.traceway.auth.Access;
import com.tracewayapp.traceway.auth.AppAuth;
import com.tracewayapp.traceway.dashboards.backfill.DashboardBackfills;
import com.tracewayapp.traceway.http.Router;
import com.tracewayapp.traceway.middleware.RateLimit;
import com.tracewayapp.traceway.middleware.Transactional;
import com.tracewayapp.traceway.projects.ProjectHooks;
import com.tracewayapp.traceway.slo.SloWorker;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Duration;

/** Dashboards, their templates and share links, saved filters, the metric reads that fill widgets, and SLOs. */
@Singleton
public final class DashboardsModule implements Module {
    private final SloWorker sloWorker;
    private final AppAuth appAuth;
    private final Access access;
    private final DashboardController dashboardController;
    private final ProjectHooks projectHooks;
    private final TemplateInstaller templateInstaller;
    private final Transactional transactional;
    private final TemplateController templateController;
    private final StarController starController;
    private final EmbedController embedController;
    private final TransferController transferController;
    private final WidgetController widgetController;
    private final DashboardBackfills dashboardBackfills;

    @Inject
    DashboardsModule(SloWorker sloWorker, AppAuth appAuth, Access access, DashboardController dashboardController,
            ProjectHooks projectHooks, TemplateInstaller templateInstaller, Transactional transactional,
            TemplateController templateController, StarController starController, EmbedController embedController,
            TransferController transferController, WidgetController widgetController, DashboardBackfills dashboardBackfills) {
        this.sloWorker = sloWorker;
        this.appAuth = appAuth;
        this.access = access;
        this.dashboardController = dashboardController;
        this.projectHooks = projectHooks;
        this.templateInstaller = templateInstaller;
        this.transactional = transactional;
        this.templateController = templateController;
        this.starController = starController;
        this.embedController = embedController;
        this.transferController = transferController;
        this.widgetController = widgetController;
        this.dashboardBackfills = dashboardBackfills;
    }

    @Override
    public String name() {
        return "dashboards";
    }

    @Override
    public void init(App app) {
        projectHooks.addAfterInsert(templateInstaller::ensureBrowserDefault);
        projectHooks.addPopulateDashboards(templateInstaller::populateDefaults);
    }

    @Override
    public void start(App app) {
        sloWorker.start();
    }

    @Override
    public void stop(App app) {
        sloWorker.stop();
    }

    @Override
    public void migrated(App app) throws Exception {
        dashboardBackfills.run();
    }

    @Override
    public void routes(App app, Router.Group api, Router.Group root) {
        api.get("/dashboards", appAuth::authenticate, access::requireProject, transactional::handle, dashboardController::list);
        api.post("/dashboards", appAuth::authenticate, transactional::handle, dashboardController::create);
        api.get("/dashboards/library", appAuth::authenticate, transactional::handle, dashboardController::library);
        api.post("/dashboards/populate-defaults", appAuth::authenticate, access::requireProject, access::requireWrite, transactional::handle, templateController::populateDefaults);
        api.get("/dashboards/starred", appAuth::authenticate, access::requireProject, transactional::handle, starController::list);
        api.put("/dashboards/reorder", appAuth::authenticate, access::requireProject, access::requireWrite, transactional::handle, dashboardController::reorder);
        api.post("/dashboards/:id/embed-token", appAuth::authenticate, access::requireProject, access::requireWrite, transactional::handle, embedController::createToken);
        api.get("/embedded-dashboards/:uuid", RateLimit.perIp(60, Duration.ofMinutes(1)), embedController::dashboard);
        api.get("/embedded-dashboards/:uuid/widgets/:wid", RateLimit.perIp(600, Duration.ofMinutes(1)), embedController::widget);
        api.get("/dashboards/:id", appAuth::authenticate, transactional::handle, dashboardController::get);
        api.put("/dashboards/:id", appAuth::authenticate, transactional::handle, dashboardController::update);
        api.delete("/dashboards/:id", appAuth::authenticate, transactional::handle, dashboardController::delete);
        api.get("/dashboards/export", appAuth::authenticate, transactional::handle, transferController::exportOrganization);
        api.post("/dashboards/import", appAuth::authenticate, transactional::handle, transferController::importDashboards);
        api.post("/dashboards/import/grafana", appAuth::authenticate, transactional::handle, transferController::importGrafana);
        api.get("/dashboards/:id/export", appAuth::authenticate, transactional::handle, transferController::export);
        api.put("/dashboards/:id/apply", appAuth::authenticate, transactional::handle, dashboardController::apply);
        api.delete("/dashboards/:id/apply/:projectId", appAuth::authenticate, transactional::handle, dashboardController::unapply);
        api.post("/dashboards/:id/copy", appAuth::authenticate, transactional::handle, dashboardController::copy);
        api.post("/dashboards/:id/widgets", appAuth::authenticate, transactional::handle, widgetController::add);
        api.put("/dashboards/:id/widgets/reorder", appAuth::authenticate, transactional::handle, widgetController::reorder);
        api.put("/dashboards/:id/widgets/:wid", appAuth::authenticate, transactional::handle, widgetController::update);
        api.delete("/dashboards/:id/widgets/:wid", appAuth::authenticate, transactional::handle, widgetController::delete);
        api.put("/dashboards/:id/widgets/:wid/star", appAuth::authenticate, access::requireProject, access::requireWrite, transactional::handle, starController::toggle);
        api.put("/starred-widgets/reorder", appAuth::authenticate, access::requireProject, access::requireWrite, transactional::handle, starController::reorder);
        api.put("/starred-widgets/:id", appAuth::authenticate, access::requireProject, access::requireWrite, transactional::handle, starController::updateLayout);
        api.get("/dashboard-templates", appAuth::authenticate, transactional::handle, templateController::list);
        api.post("/dashboard-templates/:key/install", appAuth::authenticate, transactional::handle, templateController::install);
    }
}
