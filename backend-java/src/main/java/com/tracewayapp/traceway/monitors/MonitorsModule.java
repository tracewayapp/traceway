package com.tracewayapp.traceway.monitors;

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
 * The monitors domain. Routes are registered exactly as {@code controllers/routes.go} registers them (same paths, same
 * middleware chains); {@code Stub.todo} marks a handler not ported yet.
 */
public final class MonitorsModule implements Module {
    @Override
    public String name() {
        return "monitors";
    }

    @Override
    public void routes(App app, Router.Group api, Router.Group root) {
        api.get("/synthetics/checks", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("SyntheticCheckController.List"));
        api.post("/synthetics/overview", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("SyntheticCheckController.Overview"));
        api.post("/synthetics/checks", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("SyntheticCheckController.Create"));
        api.get("/synthetics/checks/:id", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("SyntheticCheckController.Get"));
        api.put("/synthetics/checks/:id", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("SyntheticCheckController.Update"));
        api.delete("/synthetics/checks/:id", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("SyntheticCheckController.Delete"));
        api.post("/synthetics/checks/:id/run", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("SyntheticCheckController.RunNow"));
        api.post("/synthetics/checks/:id/results", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("SyntheticCheckController.Results"));
        api.get("/synthetics/screenshot", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("SyntheticCheckController.Screenshot"));
        api.get("/synthetics/output", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("SyntheticCheckController.Output"));
        api.post("/synthetics/checks/:id/series", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Stub.todo("SyntheticCheckController.Series"));
        api.get("/synthetics/open-count", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("SyntheticCheckController.OpenCount"));
        api.post("/runners/poll", RunnerAuth.USE_RUNNER_AUTH, Stub.todo("SyntheticRunnerController.Poll"));
        api.post("/runners/results/:runId", RunnerAuth.USE_RUNNER_AUTH, Stub.todo("SyntheticRunnerController.Result"));
        api.get("/organizations/:organizationId/status-pages", AppAuth.USE_APP_AUTH, Access.REQUIRE_ORGANIZATION_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("StatusPageController.List"));
        api.post("/organizations/:organizationId/status-pages", AppAuth.USE_APP_AUTH, Access.REQUIRE_ADMIN_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("StatusPageController.Create"));
        api.put("/organizations/:organizationId/status-pages/:id", AppAuth.USE_APP_AUTH, Access.REQUIRE_ADMIN_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("StatusPageController.Update"));
        api.delete("/organizations/:organizationId/status-pages/:id", AppAuth.USE_APP_AUTH, Access.REQUIRE_ADMIN_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("StatusPageController.Delete"));
        api.post("/organizations/:organizationId/status-pages/:id/logo", AppAuth.USE_APP_AUTH, Access.REQUIRE_ADMIN_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("StatusPageController.UploadLogo"));
        api.get("/organizations/:organizationId/overview/servers", AppAuth.USE_APP_AUTH, Access.REQUIRE_ORGANIZATION_ACCESS, Stub.todo("OrganizationOverviewController.Servers"));
        api.post("/organizations/:organizationId/overview/issues", AppAuth.USE_APP_AUTH, Access.REQUIRE_ORGANIZATION_ACCESS, Stub.todo("OrganizationOverviewController.Issues"));
        api.post("/organizations/:organizationId/overview/pages", AppAuth.USE_APP_AUTH, Access.REQUIRE_ORGANIZATION_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("OrganizationOverviewController.Pages"));
        api.get("/organizations/:organizationId/overview/counts", AppAuth.USE_APP_AUTH, Access.REQUIRE_ORGANIZATION_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("OrganizationOverviewController.Counts"));
        api.post("/organizations/:organizationId/overview/incidents", AppAuth.USE_APP_AUTH, Access.REQUIRE_ORGANIZATION_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("OrganizationOverviewController.Incidents"));
        api.get("/organizations/:organizationId/overview/monitors", AppAuth.USE_APP_AUTH, Access.REQUIRE_ORGANIZATION_ACCESS, Stub.todo("OrganizationOverviewController.Monitors"));
        api.get("/organizations/:organizationId/incidents", AppAuth.USE_APP_AUTH, Access.REQUIRE_ORGANIZATION_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("IncidentController.List"));
        api.get("/organizations/:organizationId/incidents/:incidentId/updates", AppAuth.USE_APP_AUTH, Access.REQUIRE_ORGANIZATION_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("IncidentController.ListUpdates"));
        api.get("/organizations/:organizationId/status-pages/:id/incidents", AppAuth.USE_APP_AUTH, Access.REQUIRE_ORGANIZATION_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("IncidentController.ListForStatusPage"));
        api.post("/organizations/:organizationId/status-pages/:id/incidents", AppAuth.USE_APP_AUTH, Access.REQUIRE_ADMIN_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("IncidentController.Create"));
        api.put("/organizations/:organizationId/incidents/:incidentId", AppAuth.USE_APP_AUTH, Access.REQUIRE_ADMIN_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("IncidentController.Update"));
        api.delete("/organizations/:organizationId/incidents/:incidentId", AppAuth.USE_APP_AUTH, Access.REQUIRE_ADMIN_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("IncidentController.Delete"));
        api.post("/organizations/:organizationId/incidents/:incidentId/updates", AppAuth.USE_APP_AUTH, Access.REQUIRE_ADMIN_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("IncidentController.CreateUpdate"));
        api.delete("/organizations/:organizationId/incidents/:incidentId/updates/:updateId", AppAuth.USE_APP_AUTH, Access.REQUIRE_ADMIN_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("IncidentController.DeleteUpdate"));
        api.get("/post-mortems", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("PostMortemController.List"));
        api.get("/post-mortems/:id", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("PostMortemController.Get"));
        api.get("/post-mortems/:id/activity", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("PostMortemController.Activity"));
        api.post("/post-mortems", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("PostMortemController.Create"));
        api.put("/post-mortems/:id", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("PostMortemController.Update"));
        api.delete("/post-mortems/:id", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Access.REQUIRE_WRITE_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("PostMortemController.Delete"));
        api.get("/status/:slug", RateLimit.perIp(30, Duration.ofMinutes(1)), Stub.todo("StatusPageController.Public"));
        api.get("/status/:slug/logo", RateLimit.perIp(60, Duration.ofMinutes(1)), Stub.todo("StatusPageController.PublicLogo"));
    }
}
