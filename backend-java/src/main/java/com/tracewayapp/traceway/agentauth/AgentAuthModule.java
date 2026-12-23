package com.tracewayapp.traceway.agentauth;

import com.tracewayapp.traceway.accounts.AgentWriteEventRepository;
import com.tracewayapp.traceway.accounts.PersonalAccessTokenRepository;
import com.tracewayapp.traceway.accounts.RefreshTokenRepository;
import com.tracewayapp.traceway.app.App;
import com.tracewayapp.traceway.app.Module;
import com.tracewayapp.traceway.agentauth.sso.OAuthSessionRepository;
import com.tracewayapp.traceway.agentauth.sso.SsoController;
import com.tracewayapp.traceway.auth.AppAuth;
import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.http.Handler;
import com.tracewayapp.traceway.http.Router;
import com.tracewayapp.traceway.middleware.Bodies;
import com.tracewayapp.traceway.middleware.Cors;
import com.tracewayapp.traceway.middleware.RateLimit;
import com.tracewayapp.traceway.middleware.Transactional;
import com.tracewayapp.traceway.ops.retention.PruneWorker;
import org.jdbi.v3.core.Handle;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * The agentauth domain. Routes are registered exactly as {@code controllers/routes.go} registers them (same paths, same
 * middleware chains).
 */
public final class AgentAuthModule implements Module {
    private static final Duration AGENT_WRITE_EVENT_RETENTION = Duration.ofDays(90);

    private SsoController sso;
    private List<PruneWorker> pruneWorkers = List.of();

    @Override
    public String name() {
        return "agentauth";
    }

    @Override
    public void init(App app) {
        Repositories.register(DeviceAuthorizationRepository.class, new DeviceAuthorizationRepository.Sql());
        Repositories.register(AuthorizationCodeRepository.class, new AuthorizationCodeRepository.Sql());
        Repositories.register(OauthClientRepository.class, new OauthClientRepository.Sql());
        Repositories.register(OAuthSessionRepository.class, new OAuthSessionRepository.Sql());
        Repositories.register(SetupTokenRepository.class, new SetupTokenRepository.Sql());
        Repositories.register(SetupPlanRepository.class, new SetupPlanRepository.Sql());
        Issuer.init(app.config());
        sso = SsoController.create(app.config());
    }

    @Override
    public void start(App app) {
        pruneWorkers = List.of(
                PruneWorker.start("oauth_sessions", tx -> OAuthSessionRepository.get().pruneExpired(tx, Instant.now())),
                PruneWorker.start("auth_tokens", AgentAuthModule::pruneAuthTokens));
    }

    @Override
    public void stop(App app) {
        pruneWorkers.forEach(PruneWorker::close);
    }

    private static int pruneAuthTokens(Handle tx) {
        Instant now = Instant.now();
        return DeviceAuthorizationRepository.get().pruneExpired(tx, now)
                + RefreshTokenRepository.get().pruneExpired(tx, now)
                + PersonalAccessTokenRepository.get().pruneExpired(tx, now)
                + AuthorizationCodeRepository.get().pruneExpired(tx, now)
                + OauthClientRepository.get().pruneStale(tx, now)
                + SetupTokenRepository.get().pruneExpired(tx, now)
                + SetupPlanRepository.get().pruneOld(tx, now)
                + AgentWriteEventRepository.get().pruneOlderThan(tx, now.minus(AGENT_WRITE_EVENT_RETENTION));
    }

    @Override
    public void routes(App app, Router.Group api, Router.Group root) {
        List<String> wellKnown = List.of("GET", "OPTIONS");
        root.match(wellKnown, "/.well-known/oauth-authorization-server", Cors.WELL_KNOWN_CORS, WellKnown.AUTHORIZATION_SERVER);
        root.match(wellKnown, "/.well-known/oauth-protected-resource", Cors.WELL_KNOWN_CORS, WellKnown.PROTECTED_RESOURCE);
        root.match(wellKnown, "/.well-known/oauth-protected-resource/mcp", Cors.WELL_KNOWN_CORS, WellKnown.PROTECTED_RESOURCE_MCP);
        root.match(wellKnown, "/.well-known/oauth-protected-resource/mcp/write", Cors.WELL_KNOWN_CORS, WellKnown.PROTECTED_RESOURCE_MCP_WRITE);
        Handler tokenRateLimit = RateLimit.oauthTokenPerIp(60, Duration.ofMinutes(1));
        api.get("/me/agent-connections", AppAuth.USE_APP_AUTH, AgentConnectionController::list);
        api.get("/auth/providers", sso::listProviders);
        api.get("/auth/start/:provider", RateLimit.perIp(20, Duration.ofMinutes(1)), Transactional.TRANSACTIONAL, sso::begin);
        api.get("/auth/callback/:provider", RateLimit.perIp(20, Duration.ofMinutes(1)), Transactional.TRANSACTIONAL, sso::callback);
        api.post("/auth/finish-setup", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, sso::finishSetup);
        api.match(List.of("POST", "OPTIONS"), "/auth/device/authorize", Cors.OAUTH_CORS, RateLimit.perIp(10, Duration.ofMinutes(1)), Bodies.BUFFER_AUTH_BODY, DeviceAuthController::authorize);
        api.match(List.of("POST", "OPTIONS"), "/auth/device/token", Cors.OAUTH_CORS, tokenRateLimit, Bodies.BUFFER_AUTH_BODY, DeviceAuthController::token);
        api.match(List.of("POST", "OPTIONS"), "/auth/token", Cors.OAUTH_CORS, tokenRateLimit, Bodies.BUFFER_AUTH_BODY, DeviceAuthController::token);
        api.match(List.of("POST", "OPTIONS"), "/auth/logout", Cors.OAUTH_CORS, RateLimit.perIp(20, Duration.ofMinutes(1)), Bodies.BUFFER_AUTH_BODY, DeviceAuthController::logout);
        api.get("/device", AppAuth.USE_APP_AUTH, DeviceAuthController::lookup);
        api.post("/device/approve", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, DeviceAuthController::approve);
        api.post("/device/deny", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, DeviceAuthController::deny);
        api.match(List.of("POST", "OPTIONS"), "/oauth/register", Cors.OAUTH_CORS, RateLimit.perIp(10, Duration.ofMinutes(1)), Bodies.BUFFER_AUTH_BODY, Transactional.TRANSACTIONAL, OauthAuthorizeController::register);
        api.get("/oauth/client", AppAuth.USE_APP_AUTH, OauthAuthorizeController::lookup);
        api.post("/oauth/approve", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, OauthAuthorizeController::approve);
        api.post("/oauth/deny", AppAuth.USE_APP_AUTH, OauthAuthorizeController::deny);
        api.post("/setup-tokens", AppAuth.USE_APP_AUTH, RateLimit.perUser(10, Duration.ofHours(1)), Transactional.TRANSACTIONAL, SetupTokenController::create);
        api.get("/setup/session", RateLimit.perIp(60, Duration.ofMinutes(1)), SetupAuth.USE_SETUP_AUTH, Transactional.TRANSACTIONAL, SetupController::getSession);
        api.put("/setup/plan", RateLimit.perIp(20, Duration.ofMinutes(1)), SetupAuth.USE_SETUP_AUTH, Transactional.TRANSACTIONAL, SetupController::submitPlan);
        api.get("/setup/plan", RateLimit.perIp(60, Duration.ofMinutes(1)), SetupAuth.USE_SETUP_AUTH, Transactional.TRANSACTIONAL, SetupController::getPlan);
        api.get("/setup/drafts", AppAuth.USE_APP_AUTH, RateLimit.perUser(60, Duration.ofMinutes(1)), Transactional.TRANSACTIONAL, SetupController::listDraft);
        api.post("/setup/drafts/:id/approve", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, SetupController::approveDraft);
        api.post("/setup/drafts/:id/reject", AppAuth.USE_APP_AUTH, Transactional.TRANSACTIONAL, SetupController::rejectDraft);
    }
}
