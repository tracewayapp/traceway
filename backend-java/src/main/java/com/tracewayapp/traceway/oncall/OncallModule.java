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
        api.get("/organizations/:organizationId/teams", AppAuth::authenticate, Access::requireOrganization, Transactional::handle, TeamController::list);
        api.post("/organizations/:organizationId/teams", AppAuth::authenticate, Access::requireAdmin, Transactional::handle, TeamController::create);
        api.put("/organizations/:organizationId/teams/:teamId", AppAuth::authenticate, Access::requireAdmin, Transactional::handle, TeamController::update);
        api.delete("/organizations/:organizationId/teams/:teamId", AppAuth::authenticate, Access::requireAdmin, Transactional::handle, TeamController::delete);
        api.put("/organizations/:organizationId/teams/:teamId/members", AppAuth::authenticate, Access::requireAdmin, Transactional::handle, TeamController::setMembers);
        api.put("/organizations/:organizationId/teams/:teamId/projects", AppAuth::authenticate, Access::requireAdmin, Transactional::handle, TeamController::setProjects);
        api.get("/organizations/:organizationId/schedules", AppAuth::authenticate, Access::requireOrganization, Transactional::handle, OncallController::listSchedules);
        api.post("/organizations/:organizationId/schedules", AppAuth::authenticate, Access::requireAdmin, Transactional::handle, OncallController::createSchedule);
        api.get("/organizations/:organizationId/schedules/:scheduleId", AppAuth::authenticate, Access::requireOrganization, Transactional::handle, OncallController::getSchedule);
        api.put("/organizations/:organizationId/schedules/:scheduleId", AppAuth::authenticate, Access::requireAdmin, Transactional::handle, OncallController::updateSchedule);
        api.delete("/organizations/:organizationId/schedules/:scheduleId", AppAuth::authenticate, Access::requireAdmin, Transactional::handle, OncallController::deleteSchedule);
        api.get("/organizations/:organizationId/schedules/:scheduleId/timeline", AppAuth::authenticate, Access::requireOrganization, Transactional::handle, OncallController::timeline);
        api.post("/organizations/:organizationId/schedules/:scheduleId/overrides", AppAuth::authenticate, Access::requireOrganization, Transactional::handle, OncallController::createOverride);
        api.delete("/organizations/:organizationId/schedules/:scheduleId/overrides/:overrideId", AppAuth::authenticate, Access::requireOrganization, Transactional::handle, OncallController::deleteOverride);
        api.get("/organizations/:organizationId/oncall/now", AppAuth::authenticate, Access::requireOrganization, Transactional::handle, OncallController::now);
        api.get("/oncall/current", AppAuth::authenticate, Access::requireProject, Transactional::handle, OncallController::current);
        api.get("/escalation-policies", AppAuth::authenticate, Access::requireProject, Transactional::handle, EscalationPolicyController::listForProject);
        api.get("/organizations/:organizationId/escalation-policies", AppAuth::authenticate, Access::requireOrganization, Transactional::handle, EscalationPolicyController::listForOrganization);
        api.post("/organizations/:organizationId/escalation-policies", AppAuth::authenticate, Access::requireAdmin, Transactional::handle, EscalationPolicyController::create);
        api.put("/organizations/:organizationId/escalation-policies/:id", AppAuth::authenticate, Access::requireAdmin, Transactional::handle, EscalationPolicyController::update);
        api.delete("/organizations/:organizationId/escalation-policies/:id", AppAuth::authenticate, Access::requireAdmin, Transactional::handle, EscalationPolicyController::delete);
        api.post("/pages", AppAuth::authenticate, Access::requireProject, Transactional::handle, PageController::list);
        api.post("/pages/for-issues", AppAuth::authenticate, Access::requireProject, Transactional::handle, PageController::unresolvedForIssues);
        api.post("/pages/bulk-acknowledge", AppAuth::authenticate, Access::requireProject, Transactional::handle, PageController::bulkAcknowledge);
        api.post("/pages/bulk-resolve", AppAuth::authenticate, Access::requireProject, Transactional::handle, PageController::bulkResolve);
        api.get("/pages/open-count", AppAuth::authenticate, Access::requireProject, Transactional::handle, PageController::openCount);
        api.get("/pages/:id", AppAuth::authenticate, Access::requireProject, Transactional::handle, PageController::get);
        api.post("/pages/:id/acknowledge", AppAuth::authenticate, Access::requireProject, Transactional::handle, PageController::acknowledge);
        api.post("/pages/:id/resolve", AppAuth::authenticate, Access::requireProject, Transactional::handle, PageController::resolve);
        api.get("/contact-methods", AppAuth::authenticate, Transactional::handle, ContactMethodController::list);
        api.post("/contact-methods", AppAuth::authenticate, RateLimit.perUser(20, Duration.ofMinutes(10)), Transactional::handle, ContactMethodController::create);
        api.put("/contact-methods/:id", AppAuth::authenticate, RateLimit.perUser(30, Duration.ofMinutes(10)), Transactional::handle, ContactMethodController::update);
        api.delete("/contact-methods/:id", AppAuth::authenticate, Transactional::handle, ContactMethodController::delete);
        api.post("/contact-methods/:id/test", AppAuth::authenticate, RateLimit.perUser(10, Duration.ofMinutes(10)), ContactMethodController::test);
        api.post("/contact-methods/:id/verify", AppAuth::authenticate, RateLimit.perUser(10, Duration.ofMinutes(1)), ContactMethodController::verify);
        api.post("/contact-methods/:id/resend-code", AppAuth::authenticate, RateLimit.perUser(3, Duration.ofMinutes(5)), Transactional::handle, ContactMethodController::resendCode);
        api.get("/user-notification-rules", AppAuth::authenticate, Transactional::handle, UserNotificationRuleController::get);
        api.put("/user-notification-rules", AppAuth::authenticate, Transactional::handle, UserNotificationRuleController::put);
        api.get("/ack/:token", RateLimit.perIp(30, Duration.ofMinutes(1)), Transactional::handle, AckController::get);
        api.post("/ack/:token", RateLimit.perIp(10, Duration.ofMinutes(1)), Transactional::handle, AckController::acknowledge);
    }
}
