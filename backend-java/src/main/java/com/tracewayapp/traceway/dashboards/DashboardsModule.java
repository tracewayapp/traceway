package com.tracewayapp.traceway.dashboards;

import com.tracewayapp.traceway.app.App;
import com.tracewayapp.traceway.app.Module;
import com.tracewayapp.traceway.app.Stub;
import com.tracewayapp.traceway.auth.Access;
import com.tracewayapp.traceway.auth.AppAuth;
import com.tracewayapp.traceway.http.Router;
import com.tracewayapp.traceway.middleware.RateLimit;
import com.tracewayapp.traceway.middleware.Transactional;
import java.time.Duration;

/**
 * The dashboards domain. Routes are registered exactly as {@code controllers/routes.go} registers them (same paths, same
 * middleware chains); {@code Stub.todo} marks a handler not ported yet.
 */
public final class DashboardsModule implements Module {
    @Override
    public String name() {
        return "dashboards";
    }

    @Override
    public void routes(App app, Router.Group api, Router.Group root) {
        api.get("/dashboards", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("DashboardsController.List"));
        api.post("/dashboards", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, Stub.todo("DashboardsController.Create"));
        api.get("/dashboards/library", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, Stub.todo("DashboardsController.Library"));
        api.post("/dashboards/populate-defaults", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("DashboardsController.PopulateDefaults"));
        api.get("/dashboards/starred", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("DashboardsController.ListStarred"));
        api.put("/dashboards/reorder", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("DashboardsController.Reorder"));
        api.post("/dashboards/:id/embed-token", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("DashboardsController.CreateEmbedToken"));
        api.get("/embedded-dashboards/:uuid", RateLimit.perIp(60, Duration.ofMinutes(1)), Stub.todo("DashboardsController.GetEmbed"));
        api.get("/embedded-dashboards/:uuid/widgets/:wid", RateLimit.perIp(600, Duration.ofMinutes(1)), Stub.todo("DashboardsController.GetEmbedWidget"));
        api.get("/dashboards/:id", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, Stub.todo("DashboardsController.Get"));
        api.put("/dashboards/:id", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, Stub.todo("DashboardsController.Update"));
        api.delete("/dashboards/:id", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, Stub.todo("DashboardsController.Delete"));
        api.get("/dashboards/export", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, Stub.todo("DashboardsController.ExportOrganization"));
        api.post("/dashboards/import", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, Stub.todo("DashboardsController.Import"));
        api.post("/dashboards/import/grafana", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, Stub.todo("DashboardsController.ImportGrafana"));
        api.get("/dashboards/:id/export", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, Stub.todo("DashboardsController.Export"));
        api.put("/dashboards/:id/apply", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, Stub.todo("DashboardsController.Apply"));
        api.delete("/dashboards/:id/apply/:projectId", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, Stub.todo("DashboardsController.Unapply"));
        api.post("/dashboards/:id/copy", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, Stub.todo("DashboardsController.Copy"));
        api.post("/dashboards/:id/widgets", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, Stub.todo("DashboardsController.AddWidget"));
        api.put("/dashboards/:id/widgets/reorder", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, Stub.todo("DashboardsController.ReorderWidgets"));
        api.put("/dashboards/:id/widgets/:wid", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, Stub.todo("DashboardsController.UpdateWidget"));
        api.delete("/dashboards/:id/widgets/:wid", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, Stub.todo("DashboardsController.DeleteWidget"));
        api.put("/dashboards/:id/widgets/:wid/star", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("DashboardsController.ToggleStar"));
        api.put("/starred-widgets/reorder", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("DashboardsController.ReorderStarred"));
        api.put("/starred-widgets/:id", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("DashboardsController.UpdateStarredLayout"));
        api.get("/dashboard-templates", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, Stub.todo("DashboardTemplateController.List"));
        api.post("/dashboard-templates/:key/install", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, Stub.todo("DashboardTemplateController.Install"));
    }
}
