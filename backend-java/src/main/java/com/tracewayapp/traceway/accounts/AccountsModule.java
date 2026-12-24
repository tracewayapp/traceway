package com.tracewayapp.traceway.accounts;

import com.tracewayapp.traceway.app.App;
import com.tracewayapp.traceway.app.Module;
import com.tracewayapp.traceway.auth.Access;
import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.auth.AppAuth;
import com.tracewayapp.traceway.http.Router;
import com.tracewayapp.traceway.middleware.Bodies;
import com.tracewayapp.traceway.middleware.RateLimit;
import com.tracewayapp.traceway.middleware.Transactional;
import java.time.Duration;

/**
 * The accounts domain.: users, organizations, members, invitations, password resets, preferences and personal access
 * tokens. Routes are registered as {@code controllers/routes.go} registers them.
 */
public final class AccountsModule implements Module {
    @Override
    public String name() {
        return "accounts";
    }

    @Override
    public void init(App app) {
        Repositories.register(UserRepository.class, new SqlUserRepository());
        Repositories.register(OrganizationRepository.class, new SqlOrganizationRepository());
        Repositories.register(InvitationRepository.class, new SqlInvitationRepository());
        Repositories.register(ProjectUserRoleRepository.class, new ProjectUserRoleRepository.Sql());
        Repositories.register(UserPreferenceRepository.class, new UserPreferenceRepository.Sql());
        Repositories.register(PersonalAccessTokenRepository.class, new PersonalAccessTokenRepository.Sql());
        Repositories.register(AgentWriteEventRepository.class, new AgentWriteEventRepository.Sql());
        Repositories.register(RefreshTokenRepository.class, new RefreshTokenRepository.Sql());
        AuthController.init(app.config());
        OrganizationController.init(app.config());
        InvitationController.init(app.config());
        PasswordResetController.init(app.config());
    }

    @Override
    public void routes(App app, Router.Group api, Router.Group root) {
        api.post("/login", RateLimit.perIp(10, Duration.ofMinutes(1)), Bodies.BUFFER_AUTH_BODY, Transactional.TRANSACTIONAL, AuthController::login);
        api.post("/register", RateLimit.perIp(10, Duration.ofMinutes(1)), Bodies.BUFFER_AUTH_BODY, Transactional.TRANSACTIONAL, AuthController::register);
        api.get("/me/login-bundle", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, AuthController::loginBundle);
        api.get("/me/invitations", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, InvitationController::listMine);
        api.post("/me/invitations/:id/accept", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, InvitationController::acceptMine);
        api.get("/me/preferences", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, PreferencesController::get);
        api.put("/me/preferences/span-viewer", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, PreferencesController::putSpanViewer);
        api.put("/me/preferences/language", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, PreferencesController::putLanguage);
        api.post("/personal-access-tokens", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, PatController::create);
        api.get("/personal-access-tokens", AppAuth.USE_APP_AUTH, PatController::list);
        api.delete("/personal-access-tokens/:id", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, PatController::revoke);
        if (!app.config().cloudMode()) {
            api.get("/has-organizations", Transactional.TRANSACTIONAL, AuthController::hasOrganizations);
        }
        api.post("/forgot-password", RateLimit.perIp(5, Duration.ofMinutes(1)), Bodies.BUFFER_AUTH_BODY, Transactional.TRANSACTIONAL, PasswordResetController::forgotPassword);
        api.get("/password-reset/:token", RateLimit.perIp(30, Duration.ofMinutes(1)), PasswordResetController::validateToken);
        api.post("/password-reset/:token", RateLimit.perIp(10, Duration.ofMinutes(1)), Bodies.BUFFER_AUTH_BODY, Transactional.TRANSACTIONAL, PasswordResetController::resetPassword);
        api.post("/organizations", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, OrganizationController::create);
        api.get("/organizations/:organizationId/settings", AppAuth.USE_APP_AUTH, Access.REQUIRE_ADMIN_ACCESS, OrganizationController::getSettings);
        api.put("/organizations/:organizationId/settings", AppAuth.USE_APP_AUTH, Access.REQUIRE_ADMIN_ACCESS, Transactional.TRANSACTIONAL, OrganizationController::updateSettings);
        api.get("/organizations/:organizationId/members", AppAuth.USE_APP_AUTH, Access.REQUIRE_ADMIN_ACCESS, OrganizationController::getMembers);
        api.put("/organizations/:organizationId/agent-access", AppAuth.USE_APP_AUTH, Access.REQUIRE_ADMIN_ACCESS, Transactional.TRANSACTIONAL, OrganizationController::updateAgentAccess);
        api.get("/organizations/:organizationId/agent-activity", AppAuth.USE_APP_AUTH, Access.REQUIRE_ADMIN_ACCESS, Transactional.TRANSACTIONAL, OrganizationController::agentActivity);
        api.put("/organizations/:organizationId/members/:userId", AppAuth.USE_APP_AUTH, Access.REQUIRE_ADMIN_ACCESS, Transactional.TRANSACTIONAL, OrganizationController::updateRole);
        api.delete("/organizations/:organizationId/members/:userId", AppAuth.USE_APP_AUTH, Access.REQUIRE_ADMIN_ACCESS, Transactional.TRANSACTIONAL, OrganizationController::removeMember);
        api.get("/organizations/:organizationId/members/:userId/project-roles", AppAuth.USE_APP_AUTH, Access.REQUIRE_ADMIN_ACCESS, Transactional.TRANSACTIONAL, OrganizationController::getProjectRoles);
        api.put("/organizations/:organizationId/members/:userId/project-roles/:projectId", AppAuth.USE_APP_AUTH, Access.REQUIRE_ADMIN_ACCESS, Transactional.TRANSACTIONAL, OrganizationController::updateProjectRole);
        api.post("/organizations/:organizationId/invitations", AppAuth.USE_APP_AUTH, Access.REQUIRE_ADMIN_ACCESS, Transactional.TRANSACTIONAL, InvitationController::inviteUser);
        api.get("/organizations/:organizationId/invitations", AppAuth.USE_APP_AUTH, Access.REQUIRE_ADMIN_ACCESS, InvitationController::listInvitations);
        api.delete("/organizations/:organizationId/invitations/:id", AppAuth.USE_APP_AUTH, Access.REQUIRE_ADMIN_ACCESS, Transactional.TRANSACTIONAL, InvitationController::revokeInvitation);
        api.get("/invitations/:token", RateLimit.perIp(30, Duration.ofMinutes(1)), InvitationController::getInvitationInfo);
        api.post("/invitations/:token/accept", RateLimit.perIp(10, Duration.ofMinutes(1)), Bodies.BUFFER_AUTH_BODY, Transactional.TRANSACTIONAL, InvitationController::acceptInvitation);
        api.post("/invitations/:token/accept-existing", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, InvitationController::acceptExistingUser);
    }
}
