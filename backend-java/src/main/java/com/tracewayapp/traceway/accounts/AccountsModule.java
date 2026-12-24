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
        api.post("/login", RateLimit.perIp(10, Duration.ofMinutes(1)), Bodies.BUFFER_AUTH_BODY, Transactional::handle, AuthController::login);
        api.post("/register", RateLimit.perIp(10, Duration.ofMinutes(1)), Bodies.BUFFER_AUTH_BODY, Transactional::handle, AuthController::register);
        api.get("/me/login-bundle", AppAuth::authenticate, Transactional::handle, AuthController::loginBundle);
        api.get("/me/invitations", AppAuth::authenticate, Transactional::handle, InvitationController::listMine);
        api.post("/me/invitations/:id/accept", AppAuth::authenticate, Transactional::handle, InvitationController::acceptMine);
        api.get("/me/preferences", AppAuth::authenticate, Transactional::handle, PreferencesController::get);
        api.put("/me/preferences/span-viewer", AppAuth::authenticate, Transactional::handle, PreferencesController::putSpanViewer);
        api.put("/me/preferences/language", AppAuth::authenticate, Transactional::handle, PreferencesController::putLanguage);
        api.post("/personal-access-tokens", AppAuth::authenticate, Transactional::handle, PatController::create);
        api.get("/personal-access-tokens", AppAuth::authenticate, PatController::list);
        api.delete("/personal-access-tokens/:id", AppAuth::authenticate, Transactional::handle, PatController::revoke);
        if (!app.config().cloudMode()) {
            api.get("/has-organizations", Transactional::handle, AuthController::hasOrganizations);
        }
        api.post("/forgot-password", RateLimit.perIp(5, Duration.ofMinutes(1)), Bodies.BUFFER_AUTH_BODY, Transactional::handle, PasswordResetController::forgotPassword);
        api.get("/password-reset/:token", RateLimit.perIp(30, Duration.ofMinutes(1)), PasswordResetController::validateToken);
        api.post("/password-reset/:token", RateLimit.perIp(10, Duration.ofMinutes(1)), Bodies.BUFFER_AUTH_BODY, Transactional::handle, PasswordResetController::resetPassword);
        api.post("/organizations", AppAuth::authenticate, Transactional::handle, OrganizationController::create);
        api.get("/organizations/:organizationId/settings", AppAuth::authenticate, Access::requireAdmin, OrganizationController::getSettings);
        api.put("/organizations/:organizationId/settings", AppAuth::authenticate, Access::requireAdmin, Transactional::handle, OrganizationController::updateSettings);
        api.get("/organizations/:organizationId/members", AppAuth::authenticate, Access::requireAdmin, OrganizationController::getMembers);
        api.put("/organizations/:organizationId/agent-access", AppAuth::authenticate, Access::requireAdmin, Transactional::handle, OrganizationController::updateAgentAccess);
        api.get("/organizations/:organizationId/agent-activity", AppAuth::authenticate, Access::requireAdmin, Transactional::handle, OrganizationController::agentActivity);
        api.put("/organizations/:organizationId/members/:userId", AppAuth::authenticate, Access::requireAdmin, Transactional::handle, OrganizationController::updateRole);
        api.delete("/organizations/:organizationId/members/:userId", AppAuth::authenticate, Access::requireAdmin, Transactional::handle, OrganizationController::removeMember);
        api.get("/organizations/:organizationId/members/:userId/project-roles", AppAuth::authenticate, Access::requireAdmin, Transactional::handle, OrganizationController::getProjectRoles);
        api.put("/organizations/:organizationId/members/:userId/project-roles/:projectId", AppAuth::authenticate, Access::requireAdmin, Transactional::handle, OrganizationController::updateProjectRole);
        api.post("/organizations/:organizationId/invitations", AppAuth::authenticate, Access::requireAdmin, Transactional::handle, InvitationController::inviteUser);
        api.get("/organizations/:organizationId/invitations", AppAuth::authenticate, Access::requireAdmin, InvitationController::listInvitations);
        api.delete("/organizations/:organizationId/invitations/:id", AppAuth::authenticate, Access::requireAdmin, Transactional::handle, InvitationController::revokeInvitation);
        api.get("/invitations/:token", RateLimit.perIp(30, Duration.ofMinutes(1)), InvitationController::getInvitationInfo);
        api.post("/invitations/:token/accept", RateLimit.perIp(10, Duration.ofMinutes(1)), Bodies.BUFFER_AUTH_BODY, Transactional::handle, InvitationController::acceptInvitation);
        api.post("/invitations/:token/accept-existing", AppAuth::authenticate, Transactional::handle, InvitationController::acceptExistingUser);
    }
}
