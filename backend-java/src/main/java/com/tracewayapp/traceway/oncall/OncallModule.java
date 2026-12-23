package com.tracewayapp.traceway.oncall;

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
 * The oncall domain. Routes are registered exactly as {@code controllers/routes.go} registers them (same paths, same
 * middleware chains); {@code Stub.todo} marks a handler not ported yet.
 */
public final class OncallModule implements Module {
    @Override
    public String name() {
        return "oncall";
    }

    @Override
    public void routes(App app, Router.Group api, Router.Group root) {
        api.get("/organizations/:organizationId/teams", AppAuth.USE_APP_AUTH, Access.REQUIRE_ORGANIZATION_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("TeamController.List"));
        api.post("/organizations/:organizationId/teams", AppAuth.USE_APP_AUTH, Access.REQUIRE_ADMIN_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("TeamController.Create"));
        api.put("/organizations/:organizationId/teams/:teamId", AppAuth.USE_APP_AUTH, Access.REQUIRE_ADMIN_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("TeamController.Update"));
        api.delete("/organizations/:organizationId/teams/:teamId", AppAuth.USE_APP_AUTH, Access.REQUIRE_ADMIN_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("TeamController.Delete"));
        api.put("/organizations/:organizationId/teams/:teamId/members", AppAuth.USE_APP_AUTH, Access.REQUIRE_ADMIN_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("TeamController.SetMembers"));
        api.put("/organizations/:organizationId/teams/:teamId/projects", AppAuth.USE_APP_AUTH, Access.REQUIRE_ADMIN_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("TeamController.SetProjects"));
        api.get("/organizations/:organizationId/schedules", AppAuth.USE_APP_AUTH, Access.REQUIRE_ORGANIZATION_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("OncallController.ListSchedules"));
        api.post("/organizations/:organizationId/schedules", AppAuth.USE_APP_AUTH, Access.REQUIRE_ADMIN_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("OncallController.CreateSchedule"));
        api.get("/organizations/:organizationId/schedules/:scheduleId", AppAuth.USE_APP_AUTH, Access.REQUIRE_ORGANIZATION_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("OncallController.GetSchedule"));
        api.put("/organizations/:organizationId/schedules/:scheduleId", AppAuth.USE_APP_AUTH, Access.REQUIRE_ADMIN_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("OncallController.UpdateSchedule"));
        api.delete("/organizations/:organizationId/schedules/:scheduleId", AppAuth.USE_APP_AUTH, Access.REQUIRE_ADMIN_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("OncallController.DeleteSchedule"));
        api.get("/organizations/:organizationId/schedules/:scheduleId/timeline", AppAuth.USE_APP_AUTH, Access.REQUIRE_ORGANIZATION_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("OncallController.Timeline"));
        api.post("/organizations/:organizationId/schedules/:scheduleId/overrides", AppAuth.USE_APP_AUTH, Access.REQUIRE_ORGANIZATION_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("OncallController.CreateOverride"));
        api.delete("/organizations/:organizationId/schedules/:scheduleId/overrides/:overrideId", AppAuth.USE_APP_AUTH, Access.REQUIRE_ORGANIZATION_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("OncallController.DeleteOverride"));
        api.get("/organizations/:organizationId/oncall/now", AppAuth.USE_APP_AUTH, Access.REQUIRE_ORGANIZATION_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("OncallController.Now"));
        api.get("/oncall/current", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("OncallController.Current"));
        api.get("/escalation-policies", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("EscalationPolicyController.ListForProject"));
        api.get("/organizations/:organizationId/escalation-policies", AppAuth.USE_APP_AUTH, Access.REQUIRE_ORGANIZATION_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("EscalationPolicyController.ListForOrganization"));
        api.post("/organizations/:organizationId/escalation-policies", AppAuth.USE_APP_AUTH, Access.REQUIRE_ADMIN_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("EscalationPolicyController.Create"));
        api.put("/organizations/:organizationId/escalation-policies/:id", AppAuth.USE_APP_AUTH, Access.REQUIRE_ADMIN_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("EscalationPolicyController.Update"));
        api.delete("/organizations/:organizationId/escalation-policies/:id", AppAuth.USE_APP_AUTH, Access.REQUIRE_ADMIN_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("EscalationPolicyController.Delete"));
        api.post("/pages", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("PageController.List"));
        api.post("/pages/for-issues", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("PageController.UnresolvedForIssues"));
        api.post("/pages/bulk-acknowledge", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("PageController.BulkAcknowledge"));
        api.post("/pages/bulk-resolve", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("PageController.BulkResolve"));
        api.get("/pages/open-count", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("PageController.OpenCount"));
        api.get("/pages/:id", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("PageController.Get"));
        api.post("/pages/:id/acknowledge", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("PageController.Acknowledge"));
        api.post("/pages/:id/resolve", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Transactional.TRANSACTIONAL, Stub.todo("PageController.Resolve"));
        api.get("/contact-methods", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, Stub.todo("ContactMethodController.List"));
        api.post("/contact-methods", AppAuth.USE_APP_AUTH, RateLimit.perUser(20, Duration.ofMinutes(10)), Transactional.TRANSACTIONAL, Stub.todo("ContactMethodController.Create"));
        api.put("/contact-methods/:id", AppAuth.USE_APP_AUTH, RateLimit.perUser(30, Duration.ofMinutes(10)), Transactional.TRANSACTIONAL, Stub.todo("ContactMethodController.Update"));
        api.delete("/contact-methods/:id", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, Stub.todo("ContactMethodController.Delete"));
        api.post("/contact-methods/:id/test", AppAuth.USE_APP_AUTH, RateLimit.perUser(10, Duration.ofMinutes(10)), Stub.todo("ContactMethodController.Test"));
        api.post("/contact-methods/:id/verify", AppAuth.USE_APP_AUTH, RateLimit.perUser(10, Duration.ofMinutes(1)), Stub.todo("ContactMethodController.Verify"));
        api.post("/contact-methods/:id/resend-code", AppAuth.USE_APP_AUTH, RateLimit.perUser(3, Duration.ofMinutes(5)), Transactional.TRANSACTIONAL, Stub.todo("ContactMethodController.ResendCode"));
        api.get("/user-notification-rules", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, Stub.todo("UserNotificationRuleController.Get"));
        api.put("/user-notification-rules", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, Stub.todo("UserNotificationRuleController.Put"));
        api.get("/ack/:token", RateLimit.perIp(30, Duration.ofMinutes(1)), Transactional.TRANSACTIONAL, Stub.todo("AckController.Get"));
        api.post("/ack/:token", RateLimit.perIp(10, Duration.ofMinutes(1)), Transactional.TRANSACTIONAL, Stub.todo("AckController.Acknowledge"));
    }
}
