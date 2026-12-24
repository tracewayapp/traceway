package com.tracewayapp.traceway.accounts;

import com.tracewayapp.traceway.app.App;
import com.tracewayapp.traceway.app.Module;
import com.tracewayapp.traceway.auth.Access;
import com.tracewayapp.traceway.auth.AppAuth;
import com.tracewayapp.traceway.http.Router;
import com.tracewayapp.traceway.middleware.Bodies;
import com.tracewayapp.traceway.middleware.RateLimit;
import com.tracewayapp.traceway.middleware.Transactional;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Duration;

/**
 * The accounts domain.: users, organizations, members, invitations, password resets, preferences and personal access
 * tokens. Routes are registered as {@code controllers/routes.go} registers them.
 */
@Singleton
public final class AccountsModule implements Module {
    private final Transactional transactional;
    private final AuthController authController;
    private final AppAuth appAuth;
    private final InvitationController invitationController;
    private final PreferencesController preferencesController;
    private final PatController patController;
    private final PasswordResetController passwordResetController;
    private final OrganizationController organizationController;
    private final Access access;

    @Inject
    AccountsModule(Transactional transactional, AuthController authController, AppAuth appAuth,
            InvitationController invitationController, PreferencesController preferencesController, PatController patController,
            PasswordResetController passwordResetController, OrganizationController organizationController, Access access) {
        this.transactional = transactional;
        this.authController = authController;
        this.appAuth = appAuth;
        this.invitationController = invitationController;
        this.preferencesController = preferencesController;
        this.patController = patController;
        this.passwordResetController = passwordResetController;
        this.organizationController = organizationController;
        this.access = access;
    }

    @Override
    public String name() {
        return "accounts";
    }

    @Override
    public void routes(App app, Router.Group api, Router.Group root) {
        api.post("/login", RateLimit.perIp(10, Duration.ofMinutes(1)), Bodies.BUFFER_AUTH_BODY, transactional::handle, authController::login);
        api.post("/register", RateLimit.perIp(10, Duration.ofMinutes(1)), Bodies.BUFFER_AUTH_BODY, transactional::handle, authController::register);
        api.get("/me/login-bundle", appAuth::authenticate, transactional::handle, authController::loginBundle);
        api.get("/me/invitations", appAuth::authenticate, transactional::handle, invitationController::listMine);
        api.post("/me/invitations/:id/accept", appAuth::authenticate, transactional::handle, invitationController::acceptMine);
        api.get("/me/preferences", appAuth::authenticate, transactional::handle, preferencesController::get);
        api.put("/me/preferences/span-viewer", appAuth::authenticate, transactional::handle, preferencesController::putSpanViewer);
        api.put("/me/preferences/language", appAuth::authenticate, transactional::handle, preferencesController::putLanguage);
        api.post("/personal-access-tokens", appAuth::authenticate, transactional::handle, patController::create);
        api.get("/personal-access-tokens", appAuth::authenticate, patController::list);
        api.delete("/personal-access-tokens/:id", appAuth::authenticate, transactional::handle, patController::revoke);
        if (!app.config().cloudMode()) {
            api.get("/has-organizations", transactional::handle, authController::hasOrganizations);
        }
        api.post("/forgot-password", RateLimit.perIp(5, Duration.ofMinutes(1)), Bodies.BUFFER_AUTH_BODY, transactional::handle, passwordResetController::forgotPassword);
        api.get("/password-reset/:token", RateLimit.perIp(30, Duration.ofMinutes(1)), passwordResetController::validateToken);
        api.post("/password-reset/:token", RateLimit.perIp(10, Duration.ofMinutes(1)), Bodies.BUFFER_AUTH_BODY, transactional::handle, passwordResetController::resetPassword);
        api.post("/organizations", appAuth::authenticate, transactional::handle, organizationController::create);
        api.get("/organizations/:organizationId/settings", appAuth::authenticate, access::requireAdmin, organizationController::getSettings);
        api.put("/organizations/:organizationId/settings", appAuth::authenticate, access::requireAdmin, transactional::handle, organizationController::updateSettings);
        api.get("/organizations/:organizationId/members", appAuth::authenticate, access::requireAdmin, organizationController::getMembers);
        api.put("/organizations/:organizationId/agent-access", appAuth::authenticate, access::requireAdmin, transactional::handle, organizationController::updateAgentAccess);
        api.get("/organizations/:organizationId/agent-activity", appAuth::authenticate, access::requireAdmin, transactional::handle, organizationController::agentActivity);
        api.put("/organizations/:organizationId/members/:userId", appAuth::authenticate, access::requireAdmin, transactional::handle, organizationController::updateRole);
        api.delete("/organizations/:organizationId/members/:userId", appAuth::authenticate, access::requireAdmin, transactional::handle, organizationController::removeMember);
        api.get("/organizations/:organizationId/members/:userId/project-roles", appAuth::authenticate, access::requireAdmin, transactional::handle, organizationController::getProjectRoles);
        api.put("/organizations/:organizationId/members/:userId/project-roles/:projectId", appAuth::authenticate, access::requireAdmin, transactional::handle, organizationController::updateProjectRole);
        api.post("/organizations/:organizationId/invitations", appAuth::authenticate, access::requireAdmin, transactional::handle, invitationController::inviteUser);
        api.get("/organizations/:organizationId/invitations", appAuth::authenticate, access::requireAdmin, invitationController::listInvitations);
        api.delete("/organizations/:organizationId/invitations/:id", appAuth::authenticate, access::requireAdmin, transactional::handle, invitationController::revokeInvitation);
        api.get("/invitations/:token", RateLimit.perIp(30, Duration.ofMinutes(1)), invitationController::getInvitationInfo);
        api.post("/invitations/:token/accept", RateLimit.perIp(10, Duration.ofMinutes(1)), Bodies.BUFFER_AUTH_BODY, transactional::handle, invitationController::acceptInvitation);
        api.post("/invitations/:token/accept-existing", appAuth::authenticate, transactional::handle, invitationController::acceptExistingUser);
    }
}
