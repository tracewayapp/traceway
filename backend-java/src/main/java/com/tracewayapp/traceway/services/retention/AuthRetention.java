package com.tracewayapp.traceway.services.retention;

import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.lifecycle.BackgroundWork;
import com.tracewayapp.traceway.repositories.transactional.AgentWriteEventRepository;
import com.tracewayapp.traceway.repositories.transactional.AuthorizationCodeRepository;
import com.tracewayapp.traceway.repositories.transactional.DeviceAuthorizationRepository;
import com.tracewayapp.traceway.repositories.transactional.OAuthSessionRepository;
import com.tracewayapp.traceway.repositories.transactional.OauthClientRepository;
import com.tracewayapp.traceway.repositories.transactional.PersonalAccessTokenRepository;
import com.tracewayapp.traceway.repositories.transactional.RefreshTokenRepository;
import com.tracewayapp.traceway.repositories.transactional.SetupPlanRepository;
import com.tracewayapp.traceway.repositories.transactional.SetupTokenRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.springframework.stereotype.Component;

/** Deletes logins, tokens and codes that ran out, once a day. */
@Component
class AuthRetention extends BackgroundWork {
    private static final Duration AGENT_WRITE_EVENT_RETENTION = Duration.ofDays(90);

    private final Db db;
    private final OAuthSessionRepository oAuthSessionRepository;
    private final DeviceAuthorizationRepository deviceAuthorizationRepository;
    private final RefreshTokenRepository refreshTokenRepository;
    private final PersonalAccessTokenRepository personalAccessTokenRepository;
    private final AuthorizationCodeRepository authorizationCodeRepository;
    private final OauthClientRepository oauthClientRepository;
    private final SetupTokenRepository setupTokenRepository;
    private final SetupPlanRepository setupPlanRepository;
    private final AgentWriteEventRepository agentWriteEventRepository;
    private List<PruneWorker> workers = List.of();

    AuthRetention(Db db, OAuthSessionRepository oAuthSessionRepository, DeviceAuthorizationRepository deviceAuthorizationRepository,
            RefreshTokenRepository refreshTokenRepository, PersonalAccessTokenRepository personalAccessTokenRepository,
            AuthorizationCodeRepository authorizationCodeRepository, OauthClientRepository oauthClientRepository,
            SetupTokenRepository setupTokenRepository, SetupPlanRepository setupPlanRepository,
            AgentWriteEventRepository agentWriteEventRepository) {
        this.db = db;
        this.oAuthSessionRepository = oAuthSessionRepository;
        this.deviceAuthorizationRepository = deviceAuthorizationRepository;
        this.refreshTokenRepository = refreshTokenRepository;
        this.personalAccessTokenRepository = personalAccessTokenRepository;
        this.authorizationCodeRepository = authorizationCodeRepository;
        this.oauthClientRepository = oauthClientRepository;
        this.setupTokenRepository = setupTokenRepository;
        this.setupPlanRepository = setupPlanRepository;
        this.agentWriteEventRepository = agentWriteEventRepository;
    }

    @Override
    protected void begin() {
        workers = List.of(
                PruneWorker.start(db, "oauth_sessions", () -> oAuthSessionRepository.pruneExpired(Instant.now())),
                PruneWorker.start(db, "auth_tokens", this::pruneTokens));
    }

    @Override
    protected void end() {
        workers.forEach(PruneWorker::close);
    }

    private int pruneTokens() {
        Instant now = Instant.now();
        return deviceAuthorizationRepository.pruneExpired(now)
                + refreshTokenRepository.pruneExpired(now)
                + personalAccessTokenRepository.pruneExpired(now)
                + authorizationCodeRepository.pruneExpired(now)
                + oauthClientRepository.pruneStale(now)
                + setupTokenRepository.pruneExpired(now)
                + setupPlanRepository.pruneOld(now)
                + agentWriteEventRepository.pruneOlderThan(now.minus(AGENT_WRITE_EVENT_RETENTION));
    }
}
