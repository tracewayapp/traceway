package com.tracewayapp.traceway.oncall;

import com.tracewayapp.traceway.accounts.AccountHooks;
import com.tracewayapp.traceway.app.App;
import com.tracewayapp.traceway.app.Module;
import com.tracewayapp.traceway.auth.Access;
import com.tracewayapp.traceway.auth.AppAuth;
import com.tracewayapp.traceway.http.Router;
import com.tracewayapp.traceway.middleware.RateLimit;
import com.tracewayapp.traceway.middleware.Transactional;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Duration;

/**
 * The oncall domain. Routes are registered exactly as {@code controllers/routes.go} registers them (same paths, same
 * middleware chains).
 */
@Singleton
public final class OncallModule implements Module {
    private final AccountHooks accountHooks;
    private final Escalator escalator;
    private final AppAuth appAuth;
    private final Transactional transactional;
    private final OncallController oncallController;
    private final Access access;
    private final EscalationPolicyController escalationPolicyController;
    private final ContactMethodController contactMethodController;
    private final AckController ackController;
    private final OncallService oncallService;
    private final TeamController teamController;
    private final PageController pageController;
    private final UserNotificationRuleController userNotificationRuleController;

    @Inject
    OncallModule(AccountHooks accountHooks, Escalator escalator, AppAuth appAuth, Transactional transactional,
            OncallController oncallController, Access access, EscalationPolicyController escalationPolicyController,
            ContactMethodController contactMethodController, AckController ackController, OncallService oncallService,
            TeamController teamController, PageController pageController,
            UserNotificationRuleController userNotificationRuleController) {
        this.accountHooks = accountHooks;
        this.escalator = escalator;
        this.appAuth = appAuth;
        this.transactional = transactional;
        this.oncallController = oncallController;
        this.access = access;
        this.escalationPolicyController = escalationPolicyController;
        this.contactMethodController = contactMethodController;
        this.ackController = ackController;
        this.oncallService = oncallService;
        this.teamController = teamController;
        this.pageController = pageController;
        this.userNotificationRuleController = userNotificationRuleController;
    }

    @Override
    public String name() {
        return "oncall";
    }

    @Override
    public void init(App app) {
        accountHooks.memberRemoved.add(oncallService::removeMember);
    }

    @Override
    public void start(App app) {
        escalator.start();
    }

    @Override
    public void stop(App app) {
        escalator.stop();
    }

    @Override
    public void routes(App app, Router.Group api, Router.Group root) {
        api.get("/organizations/:organizationId/teams", appAuth::authenticate, access::requireOrganization, transactional::handle, teamController::list);
        api.post("/organizations/:organizationId/teams", appAuth::authenticate, access::requireAdmin, transactional::handle, teamController::create);
        api.put("/organizations/:organizationId/teams/:teamId", appAuth::authenticate, access::requireAdmin, transactional::handle, teamController::update);
        api.delete("/organizations/:organizationId/teams/:teamId", appAuth::authenticate, access::requireAdmin, transactional::handle, teamController::delete);
        api.put("/organizations/:organizationId/teams/:teamId/members", appAuth::authenticate, access::requireAdmin, transactional::handle, teamController::setMembers);
        api.put("/organizations/:organizationId/teams/:teamId/projects", appAuth::authenticate, access::requireAdmin, transactional::handle, teamController::setProjects);
        api.get("/organizations/:organizationId/schedules", appAuth::authenticate, access::requireOrganization, transactional::handle, oncallController::listSchedules);
        api.post("/organizations/:organizationId/schedules", appAuth::authenticate, access::requireAdmin, transactional::handle, oncallController::createSchedule);
        api.get("/organizations/:organizationId/schedules/:scheduleId", appAuth::authenticate, access::requireOrganization, transactional::handle, oncallController::getSchedule);
        api.put("/organizations/:organizationId/schedules/:scheduleId", appAuth::authenticate, access::requireAdmin, transactional::handle, oncallController::updateSchedule);
        api.delete("/organizations/:organizationId/schedules/:scheduleId", appAuth::authenticate, access::requireAdmin, transactional::handle, oncallController::deleteSchedule);
        api.get("/organizations/:organizationId/schedules/:scheduleId/timeline", appAuth::authenticate, access::requireOrganization, transactional::handle, oncallController::timeline);
        api.post("/organizations/:organizationId/schedules/:scheduleId/overrides", appAuth::authenticate, access::requireOrganization, transactional::handle, oncallController::createOverride);
        api.delete("/organizations/:organizationId/schedules/:scheduleId/overrides/:overrideId", appAuth::authenticate, access::requireOrganization, transactional::handle, oncallController::deleteOverride);
        api.get("/organizations/:organizationId/oncall/now", appAuth::authenticate, access::requireOrganization, transactional::handle, oncallController::now);
        api.get("/oncall/current", appAuth::authenticate, access::requireProject, transactional::handle, oncallController::current);
        api.get("/escalation-policies", appAuth::authenticate, access::requireProject, transactional::handle, escalationPolicyController::listForProject);
        api.get("/organizations/:organizationId/escalation-policies", appAuth::authenticate, access::requireOrganization, transactional::handle, escalationPolicyController::listForOrganization);
        api.post("/organizations/:organizationId/escalation-policies", appAuth::authenticate, access::requireAdmin, transactional::handle, escalationPolicyController::create);
        api.put("/organizations/:organizationId/escalation-policies/:id", appAuth::authenticate, access::requireAdmin, transactional::handle, escalationPolicyController::update);
        api.delete("/organizations/:organizationId/escalation-policies/:id", appAuth::authenticate, access::requireAdmin, transactional::handle, escalationPolicyController::delete);
        api.post("/pages", appAuth::authenticate, access::requireProject, transactional::handle, pageController::list);
        api.post("/pages/for-issues", appAuth::authenticate, access::requireProject, transactional::handle, pageController::unresolvedForIssues);
        api.post("/pages/bulk-acknowledge", appAuth::authenticate, access::requireProject, transactional::handle, pageController::bulkAcknowledge);
        api.post("/pages/bulk-resolve", appAuth::authenticate, access::requireProject, transactional::handle, pageController::bulkResolve);
        api.get("/pages/open-count", appAuth::authenticate, access::requireProject, transactional::handle, pageController::openCount);
        api.get("/pages/:id", appAuth::authenticate, access::requireProject, transactional::handle, pageController::get);
        api.post("/pages/:id/acknowledge", appAuth::authenticate, access::requireProject, transactional::handle, pageController::acknowledge);
        api.post("/pages/:id/resolve", appAuth::authenticate, access::requireProject, transactional::handle, pageController::resolve);
        api.get("/contact-methods", appAuth::authenticate, transactional::handle, contactMethodController::list);
        api.post("/contact-methods", appAuth::authenticate, RateLimit.perUser(20, Duration.ofMinutes(10)), transactional::handle, contactMethodController::create);
        api.put("/contact-methods/:id", appAuth::authenticate, RateLimit.perUser(30, Duration.ofMinutes(10)), transactional::handle, contactMethodController::update);
        api.delete("/contact-methods/:id", appAuth::authenticate, transactional::handle, contactMethodController::delete);
        api.post("/contact-methods/:id/test", appAuth::authenticate, RateLimit.perUser(10, Duration.ofMinutes(10)), contactMethodController::test);
        api.post("/contact-methods/:id/verify", appAuth::authenticate, RateLimit.perUser(10, Duration.ofMinutes(1)), contactMethodController::verify);
        api.post("/contact-methods/:id/resend-code", appAuth::authenticate, RateLimit.perUser(3, Duration.ofMinutes(5)), transactional::handle, contactMethodController::resendCode);
        api.get("/user-notification-rules", appAuth::authenticate, transactional::handle, userNotificationRuleController::get);
        api.put("/user-notification-rules", appAuth::authenticate, transactional::handle, userNotificationRuleController::put);
        api.get("/ack/:token", RateLimit.perIp(30, Duration.ofMinutes(1)), transactional::handle, ackController::get);
        api.post("/ack/:token", RateLimit.perIp(10, Duration.ofMinutes(1)), transactional::handle, ackController::acknowledge);
    }
}
