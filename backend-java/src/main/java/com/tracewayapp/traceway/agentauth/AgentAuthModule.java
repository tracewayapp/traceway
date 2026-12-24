package com.tracewayapp.traceway.agentauth;

import com.tracewayapp.traceway.accounts.AgentWriteEventRepository;
import com.tracewayapp.traceway.accounts.PersonalAccessTokenRepository;
import com.tracewayapp.traceway.accounts.RefreshTokenRepository;
import com.tracewayapp.traceway.agentauth.sso.OAuthSessionRepository;
import com.tracewayapp.traceway.agentauth.sso.SsoController;
import com.tracewayapp.traceway.app.App;
import com.tracewayapp.traceway.app.Module;
import com.tracewayapp.traceway.auth.AppAuth;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Handler;
import com.tracewayapp.traceway.http.Router;
import com.tracewayapp.traceway.middleware.Bodies;
import com.tracewayapp.traceway.middleware.Cors;
import com.tracewayapp.traceway.middleware.RateLimit;
import com.tracewayapp.traceway.middleware.Transactional;
import com.tracewayapp.traceway.ops.retention.PruneWorker;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jdbi.v3.core.Handle;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * The agentauth domain. Routes are registered exactly as {@code controllers/routes.go} registers them (same paths, same
 * middleware chains).
 */
@Singleton
public final class AgentAuthModule implements Module {
    private static final Duration AGENT_WRITE_EVENT_RETENTION = Duration.ofDays(90);

    private final OAuthSessionRepository oAuthSessionRepository;
    private final DeviceAuthorizationRepository deviceAuthorizationRepository;
    private final RefreshTokenRepository refreshTokenRepository;
    private final PersonalAccessTokenRepository personalAccessTokenRepository;
    private final AuthorizationCodeRepository authorizationCodeRepository;
    private final OauthClientRepository oauthClientRepository;
    private final SetupTokenRepository setupTokenRepository;
    private final SetupPlanRepository setupPlanRepository;
    private final AgentWriteEventRepository agentWriteEventRepository;
    private final SsoController ssoController;
    private final WellKnown wellKnown;
    private final AppAuth appAuth;
    private final AgentConnectionController agentConnectionController;
    private final Transactional transactional;
    private final DeviceAuthController deviceAuthController;
    private final OauthAuthorizeController oauthAuthorizeController;
    private final SetupTokenController setupTokenController;
    private final SetupAuth setupAuth;
    private final SetupController setupController;
    private final Db db;
    private List<PruneWorker> pruneWorkers = List.of();

    @Inject
    AgentAuthModule(OAuthSessionRepository oAuthSessionRepository, DeviceAuthorizationRepository deviceAuthorizationRepository,
            RefreshTokenRepository refreshTokenRepository, PersonalAccessTokenRepository personalAccessTokenRepository,
            AuthorizationCodeRepository authorizationCodeRepository, OauthClientRepository oauthClientRepository,
            SetupTokenRepository setupTokenRepository, SetupPlanRepository setupPlanRepository,
            AgentWriteEventRepository agentWriteEventRepository, SsoController ssoController, WellKnown wellKnown,
            AppAuth appAuth, AgentConnectionController agentConnectionController, Transactional transactional,
            DeviceAuthController deviceAuthController, OauthAuthorizeController oauthAuthorizeController,
            SetupTokenController setupTokenController, SetupAuth setupAuth, SetupController setupController, Db db) {
        this.oAuthSessionRepository = oAuthSessionRepository;
        this.deviceAuthorizationRepository = deviceAuthorizationRepository;
        this.refreshTokenRepository = refreshTokenRepository;
        this.personalAccessTokenRepository = personalAccessTokenRepository;
        this.authorizationCodeRepository = authorizationCodeRepository;
        this.oauthClientRepository = oauthClientRepository;
        this.setupTokenRepository = setupTokenRepository;
        this.setupPlanRepository = setupPlanRepository;
        this.agentWriteEventRepository = agentWriteEventRepository;
        this.ssoController = ssoController;
        this.wellKnown = wellKnown;
        this.appAuth = appAuth;
        this.agentConnectionController = agentConnectionController;
        this.transactional = transactional;
        this.deviceAuthController = deviceAuthController;
        this.oauthAuthorizeController = oauthAuthorizeController;
        this.setupTokenController = setupTokenController;
        this.setupAuth = setupAuth;
        this.setupController = setupController;
        this.db = db;
    }

    @Override
    public String name() {
        return "agentauth";
    }

    @Override
    public void start(App app) {
        pruneWorkers = List.of(
                PruneWorker.start(db, "oauth_sessions", tx -> oAuthSessionRepository.pruneExpired(tx, Instant.now())),
                PruneWorker.start(db, "auth_tokens", this::pruneAuthTokens));
    }

    @Override
    public void stop(App app) {
        pruneWorkers.forEach(PruneWorker::close);
    }

    private int pruneAuthTokens(Handle tx) {
        Instant now = Instant.now();
        return deviceAuthorizationRepository.pruneExpired(tx, now)
                + refreshTokenRepository.pruneExpired(tx, now)
                + personalAccessTokenRepository.pruneExpired(tx, now)
                + authorizationCodeRepository.pruneExpired(tx, now)
                + oauthClientRepository.pruneStale(tx, now)
                + setupTokenRepository.pruneExpired(tx, now)
                + setupPlanRepository.pruneOld(tx, now)
                + agentWriteEventRepository.pruneOlderThan(tx, now.minus(AGENT_WRITE_EVENT_RETENTION));
    }

    @Override
    public void routes(App app, Router.Group api, Router.Group root) {
        List<String> wellKnown = List.of("GET", "OPTIONS");
        root.match(wellKnown, "/.well-known/oauth-authorization-server", Cors.WELL_KNOWN_CORS, this.wellKnown::authorizationServer);
        root.match(wellKnown, "/.well-known/oauth-protected-resource", Cors.WELL_KNOWN_CORS, this.wellKnown::protectedResource);
        root.match(wellKnown, "/.well-known/oauth-protected-resource/mcp", Cors.WELL_KNOWN_CORS, this.wellKnown::protectedMcp);
        root.match(wellKnown, "/.well-known/oauth-protected-resource/mcp/write", Cors.WELL_KNOWN_CORS, this.wellKnown::protectedMcpWrite);
        Handler tokenRateLimit = RateLimit.oauthTokenPerIp(60, Duration.ofMinutes(1));
        api.get("/me/agent-connections", appAuth::authenticate, agentConnectionController::list);
        api.get("/auth/providers", ssoController::listProviders);
        api.get("/auth/start/:provider", RateLimit.perIp(20, Duration.ofMinutes(1)), transactional::handle, ssoController::begin);
        api.get("/auth/callback/:provider", RateLimit.perIp(20, Duration.ofMinutes(1)), transactional::handle, ssoController::callback);
        api.post("/auth/finish-setup", appAuth::authenticate, transactional::handle, ssoController::finishSetup);
        api.match(List.of("POST", "OPTIONS"), "/auth/device/authorize", Cors.OAUTH_CORS, RateLimit.perIp(10, Duration.ofMinutes(1)), Bodies.BUFFER_AUTH_BODY, deviceAuthController::authorize);
        api.match(List.of("POST", "OPTIONS"), "/auth/device/token", Cors.OAUTH_CORS, tokenRateLimit, Bodies.BUFFER_AUTH_BODY, deviceAuthController::token);
        api.match(List.of("POST", "OPTIONS"), "/auth/token", Cors.OAUTH_CORS, tokenRateLimit, Bodies.BUFFER_AUTH_BODY, deviceAuthController::token);
        api.match(List.of("POST", "OPTIONS"), "/auth/logout", Cors.OAUTH_CORS, RateLimit.perIp(20, Duration.ofMinutes(1)), Bodies.BUFFER_AUTH_BODY, deviceAuthController::logout);
        api.get("/device", appAuth::authenticate, deviceAuthController::lookup);
        api.post("/device/approve", appAuth::authenticate, transactional::handle, deviceAuthController::approve);
        api.post("/device/deny", appAuth::authenticate, transactional::handle, deviceAuthController::deny);
        api.match(List.of("POST", "OPTIONS"), "/oauth/register", Cors.OAUTH_CORS, RateLimit.perIp(10, Duration.ofMinutes(1)), Bodies.BUFFER_AUTH_BODY, transactional::handle, oauthAuthorizeController::register);
        api.get("/oauth/client", appAuth::authenticate, oauthAuthorizeController::lookup);
        api.post("/oauth/approve", appAuth::authenticate, transactional::handle, oauthAuthorizeController::approve);
        api.post("/oauth/deny", appAuth::authenticate, oauthAuthorizeController::deny);
        api.post("/setup-tokens", appAuth::authenticate, RateLimit.perUser(10, Duration.ofHours(1)), transactional::handle, setupTokenController::create);
        api.get("/setup/session", RateLimit.perIp(60, Duration.ofMinutes(1)), setupAuth::requireSetupToken, transactional::handle, setupController::getSession);
        api.put("/setup/plan", RateLimit.perIp(20, Duration.ofMinutes(1)), setupAuth::requireSetupToken, transactional::handle, setupController::submitPlan);
        api.get("/setup/plan", RateLimit.perIp(60, Duration.ofMinutes(1)), setupAuth::requireSetupToken, transactional::handle, setupController::getPlan);
        api.get("/setup/drafts", appAuth::authenticate, RateLimit.perUser(60, Duration.ofMinutes(1)), transactional::handle, setupController::listDraft);
        api.post("/setup/drafts/:id/approve", appAuth::authenticate, transactional::handle, setupController::approveDraft);
        api.post("/setup/drafts/:id/reject", appAuth::authenticate, transactional::handle, setupController::rejectDraft);
    }
}
