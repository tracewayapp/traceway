package com.tracewayapp.traceway.oncall;

import com.tracewayapp.traceway.accounts.AccountHooks;
import com.tracewayapp.traceway.app.App;
import com.tracewayapp.traceway.app.Module;
import com.tracewayapp.traceway.auth.Access;
import com.tracewayapp.traceway.auth.AppAuth;
import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.http.Router;
import com.tracewayapp.traceway.middleware.RateLimit;
import com.tracewayapp.traceway.middleware.Transactional;
import java.time.Duration;

/**
 * The oncall domain. Routes are registered exactly as {@code controllers/routes.go} registers them (same paths, same
 * middleware chains).
 */
public final class OncallModule implements Module {
    @Override
    public String name() {
        return "oncall";
    }

    @Override
    public void init(App app) {
        Repositories.register(TeamRepository.class, new SqlTeamRepository());
        Repositories.register(ScheduleRepository.class, new SqlScheduleRepository());
        Repositories.register(EscalationPolicyRepository.class, new SqlEscalationPolicyRepository());
        Repositories.register(PageRepository.class, new SqlPageRepository());
        Repositories.register(PageNotificationRepository.class, new SqlPageNotificationRepository());
        Repositories.register(ContactMethodRepository.class, new SqlContactMethodRepository());
        AccountHooks.MEMBER_REMOVED.add(OncallService::removeMember);
        Escalator.init(app.config());
        ContactMethodController.init(app.config());
    }

    @Override
    public void start(App app) {
        Escalator.start();
    }

    @Override
    public void stop(App app) {
        Escalator.stop();
    }

    @Override
    public void routes(App app, Router.Group api, Router.Group root) {
        api.get("/organizations/:organizationId/teams", AppAuth.USE_APP_AUTH, Access.REQUIRE_ORGANIZATION_ACCESS, Transactional.TRANSACTIONAL, TeamController::list);
        api.post("/organizations/:organizationId/teams", AppAuth.USE_APP_AUTH, Access.REQUIRE_ADMIN_ACCESS, Transactional.TRANSACTIONAL, TeamController::create);
        api.put("/organizations/:organizationId/teams/:teamId", AppAuth.USE_APP_AUTH, Access.REQUIRE_ADMIN_ACCESS, Transactional.TRANSACTIONAL, TeamController::update);
        api.delete("/organizations/:organizationId/teams/:teamId", AppAuth.USE_APP_AUTH, Access.REQUIRE_ADMIN_ACCESS, Transactional.TRANSACTIONAL, TeamController::delete);
        api.put("/organizations/:organizationId/teams/:teamId/members", AppAuth.USE_APP_AUTH, Access.REQUIRE_ADMIN_ACCESS, Transactional.TRANSACTIONAL, TeamController::setMembers);
        api.put("/organizations/:organizationId/teams/:teamId/projects", AppAuth.USE_APP_AUTH, Access.REQUIRE_ADMIN_ACCESS, Transactional.TRANSACTIONAL, TeamController::setProjects);
        api.get("/organizations/:organizationId/schedules", AppAuth.USE_APP_AUTH, Access.REQUIRE_ORGANIZATION_ACCESS, Transactional.TRANSACTIONAL, OncallController::listSchedules);
        api.post("/organizations/:organizationId/schedules", AppAuth.USE_APP_AUTH, Access.REQUIRE_ADMIN_ACCESS, Transactional.TRANSACTIONAL, OncallController::createSchedule);
        api.get("/organizations/:organizationId/schedules/:scheduleId", AppAuth.USE_APP_AUTH, Access.REQUIRE_ORGANIZATION_ACCESS, Transactional.TRANSACTIONAL, OncallController::getSchedule);
        api.put("/organizations/:organizationId/schedules/:scheduleId", AppAuth.USE_APP_AUTH, Access.REQUIRE_ADMIN_ACCESS, Transactional.TRANSACTIONAL, OncallController::updateSchedule);
        api.delete("/organizations/:organizationId/schedules/:scheduleId", AppAuth.USE_APP_AUTH, Access.REQUIRE_ADMIN_ACCESS, Transactional.TRANSACTIONAL, OncallController::deleteSchedule);
        api.get("/organizations/:organizationId/schedules/:scheduleId/timeline", AppAuth.USE_APP_AUTH, Access.REQUIRE_ORGANIZATION_ACCESS, Transactional.TRANSACTIONAL, OncallController::timeline);
        api.post("/organizations/:organizationId/schedules/:scheduleId/overrides", AppAuth.USE_APP_AUTH, Access.REQUIRE_ORGANIZATION_ACCESS, Transactional.TRANSACTIONAL, OncallController::createOverride);
        api.delete("/organizations/:organizationId/schedules/:scheduleId/overrides/:overrideId", AppAuth.USE_APP_AUTH, Access.REQUIRE_ORGANIZATION_ACCESS, Transactional.TRANSACTIONAL, OncallController::deleteOverride);
        api.get("/organizations/:organizationId/oncall/now", AppAuth.USE_APP_AUTH, Access.REQUIRE_ORGANIZATION_ACCESS, Transactional.TRANSACTIONAL, OncallController::now);
        api.get("/oncall/current", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Transactional.TRANSACTIONAL, OncallController::current);
        api.get("/escalation-policies", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Transactional.TRANSACTIONAL, EscalationPolicyController::listForProject);
        api.get("/organizations/:organizationId/escalation-policies", AppAuth.USE_APP_AUTH, Access.REQUIRE_ORGANIZATION_ACCESS, Transactional.TRANSACTIONAL, EscalationPolicyController::listForOrganization);
        api.post("/organizations/:organizationId/escalation-policies", AppAuth.USE_APP_AUTH, Access.REQUIRE_ADMIN_ACCESS, Transactional.TRANSACTIONAL, EscalationPolicyController::create);
        api.put("/organizations/:organizationId/escalation-policies/:id", AppAuth.USE_APP_AUTH, Access.REQUIRE_ADMIN_ACCESS, Transactional.TRANSACTIONAL, EscalationPolicyController::update);
        api.delete("/organizations/:organizationId/escalation-policies/:id", AppAuth.USE_APP_AUTH, Access.REQUIRE_ADMIN_ACCESS, Transactional.TRANSACTIONAL, EscalationPolicyController::delete);
        api.post("/pages", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Transactional.TRANSACTIONAL, PageController::list);
        api.post("/pages/for-issues", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Transactional.TRANSACTIONAL, PageController::unresolvedForIssues);
        api.post("/pages/bulk-acknowledge", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Transactional.TRANSACTIONAL, PageController::bulkAcknowledge);
        api.post("/pages/bulk-resolve", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Transactional.TRANSACTIONAL, PageController::bulkResolve);
        api.get("/pages/open-count", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Transactional.TRANSACTIONAL, PageController::openCount);
        api.get("/pages/:id", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Transactional.TRANSACTIONAL, PageController::get);
        api.post("/pages/:id/acknowledge", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Transactional.TRANSACTIONAL, PageController::acknowledge);
        api.post("/pages/:id/resolve", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, Transactional.TRANSACTIONAL, PageController::resolve);
        api.get("/contact-methods", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, ContactMethodController::list);
        api.post("/contact-methods", AppAuth.USE_APP_AUTH, RateLimit.perUser(20, Duration.ofMinutes(10)), Transactional.TRANSACTIONAL, ContactMethodController::create);
        api.put("/contact-methods/:id", AppAuth.USE_APP_AUTH, RateLimit.perUser(30, Duration.ofMinutes(10)), Transactional.TRANSACTIONAL, ContactMethodController::update);
        api.delete("/contact-methods/:id", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, ContactMethodController::delete);
        api.post("/contact-methods/:id/test", AppAuth.USE_APP_AUTH, RateLimit.perUser(10, Duration.ofMinutes(10)), ContactMethodController::test);
        api.post("/contact-methods/:id/verify", AppAuth.USE_APP_AUTH, RateLimit.perUser(10, Duration.ofMinutes(1)), ContactMethodController::verify);
        api.post("/contact-methods/:id/resend-code", AppAuth.USE_APP_AUTH, RateLimit.perUser(3, Duration.ofMinutes(5)), Transactional.TRANSACTIONAL, ContactMethodController::resendCode);
        api.get("/user-notification-rules", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, UserNotificationRuleController::get);
        api.put("/user-notification-rules", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, UserNotificationRuleController::put);
        api.get("/ack/:token", RateLimit.perIp(30, Duration.ofMinutes(1)), Transactional.TRANSACTIONAL, AckController::get);
        api.post("/ack/:token", RateLimit.perIp(10, Duration.ofMinutes(1)), Transactional.TRANSACTIONAL, AckController::acknowledge);
    }
}
