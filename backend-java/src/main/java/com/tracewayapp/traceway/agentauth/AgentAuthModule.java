package com.tracewayapp.traceway.agentauth;

import com.tracewayapp.traceway.app.App;
import com.tracewayapp.traceway.app.Module;
import com.tracewayapp.traceway.app.Stub;
import com.tracewayapp.traceway.auth.AppAuth;
import com.tracewayapp.traceway.http.Handler;
import com.tracewayapp.traceway.http.Router;
import com.tracewayapp.traceway.middleware.Bodies;
import com.tracewayapp.traceway.middleware.Cors;
import com.tracewayapp.traceway.middleware.RateLimit;
import com.tracewayapp.traceway.middleware.Transactional;
import java.time.Duration;
import java.util.List;

/**
 * The agentauth domain. Routes are registered exactly as {@code controllers/routes.go} registers them (same paths, same
 * middleware chains); {@code Stub.todo} marks a handler not ported yet.
 */
public final class AgentAuthModule implements Module {
    @Override
    public String name() {
        return "agentauth";
    }

    @Override
    public void init(App app) {
        Issuer.init(app.config());
    }

    @Override
    public void routes(App app, Router.Group api, Router.Group root) {
        List<String> wellKnown = List.of("GET", "OPTIONS");
        root.match(wellKnown, "/.well-known/oauth-authorization-server", Cors.WELL_KNOWN_CORS, WellKnown.AUTHORIZATION_SERVER);
        root.match(wellKnown, "/.well-known/oauth-protected-resource", Cors.WELL_KNOWN_CORS, WellKnown.PROTECTED_RESOURCE);
        root.match(wellKnown, "/.well-known/oauth-protected-resource/mcp", Cors.WELL_KNOWN_CORS, WellKnown.PROTECTED_RESOURCE_MCP);
        root.match(wellKnown, "/.well-known/oauth-protected-resource/mcp/write", Cors.WELL_KNOWN_CORS, WellKnown.PROTECTED_RESOURCE_MCP_WRITE);
        Handler tokenRateLimit = RateLimit.oauthTokenPerIp(60, Duration.ofMinutes(1));
        api.get("/me/agent-connections", AppAuth.USE_APP_AUTH, Stub.todo("AgentConnectionController.List"));
        api.get("/auth/providers", Stub.todo("OAuthController.ListProviders"));
        api.get("/auth/start/:provider", RateLimit.perIp(20, Duration.ofMinutes(1)), Transactional.TRANSACTIONAL, Stub.todo("OAuthController.Begin"));
        api.get("/auth/callback/:provider", RateLimit.perIp(20, Duration.ofMinutes(1)), Transactional.TRANSACTIONAL, Stub.todo("OAuthController.Callback"));
        api.post("/auth/finish-setup", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, Stub.todo("OAuthController.FinishSetup"));
        api.match(List.of("POST", "OPTIONS"), "/auth/device/authorize", Cors.OAUTH_CORS, RateLimit.perIp(10, Duration.ofMinutes(1)), Bodies.BUFFER_AUTH_BODY, Stub.todo("DeviceAuthController.Authorize"));
        api.match(List.of("POST", "OPTIONS"), "/auth/device/token", Cors.OAUTH_CORS, tokenRateLimit, Bodies.BUFFER_AUTH_BODY, Stub.todo("DeviceAuthController.Token"));
        api.match(List.of("POST", "OPTIONS"), "/auth/token", Cors.OAUTH_CORS, tokenRateLimit, Bodies.BUFFER_AUTH_BODY, Stub.todo("DeviceAuthController.Token"));
        api.match(List.of("POST", "OPTIONS"), "/auth/logout", Cors.OAUTH_CORS, RateLimit.perIp(20, Duration.ofMinutes(1)), Bodies.BUFFER_AUTH_BODY, Stub.todo("DeviceAuthController.Logout"));
        api.get("/device", AppAuth.USE_APP_AUTH, Stub.todo("DeviceAuthController.Lookup"));
        api.post("/device/approve", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, Stub.todo("DeviceAuthController.Approve"));
        api.post("/device/deny", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, Stub.todo("DeviceAuthController.Deny"));
        api.match(List.of("POST", "OPTIONS"), "/oauth/register", Cors.OAUTH_CORS, RateLimit.perIp(10, Duration.ofMinutes(1)), Bodies.BUFFER_AUTH_BODY, Transactional.TRANSACTIONAL, Stub.todo("OauthAuthorizeController.Register"));
        api.get("/oauth/client", AppAuth.USE_APP_AUTH, Stub.todo("OauthAuthorizeController.Lookup"));
        api.post("/oauth/approve", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, Stub.todo("OauthAuthorizeController.Approve"));
        api.post("/oauth/deny", AppAuth.USE_APP_AUTH, Stub.todo("OauthAuthorizeController.Deny"));
        api.post("/setup-tokens", AppAuth.USE_APP_AUTH, RateLimit.perUser(10, Duration.ofHours(1)), Transactional.TRANSACTIONAL, Stub.todo("SetupTokenController.Create"));
        api.get("/setup/session", RateLimit.perIp(60, Duration.ofMinutes(1)), SetupAuth.USE_SETUP_AUTH, Transactional.TRANSACTIONAL, Stub.todo("SetupController.GetSession"));
        api.put("/setup/plan", RateLimit.perIp(20, Duration.ofMinutes(1)), SetupAuth.USE_SETUP_AUTH, Transactional.TRANSACTIONAL, Stub.todo("SetupController.SubmitPlan"));
        api.get("/setup/plan", RateLimit.perIp(60, Duration.ofMinutes(1)), SetupAuth.USE_SETUP_AUTH, Transactional.TRANSACTIONAL, Stub.todo("SetupController.GetPlan"));
        api.get("/setup/drafts", AppAuth.USE_APP_AUTH, RateLimit.perUser(60, Duration.ofMinutes(1)), Transactional.TRANSACTIONAL, Stub.todo("SetupController.ListDraft"));
        api.post("/setup/drafts/:id/approve", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, Stub.todo("SetupController.ApproveDraft"));
        api.post("/setup/drafts/:id/reject", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, Stub.todo("SetupController.RejectDraft"));
    }
}
