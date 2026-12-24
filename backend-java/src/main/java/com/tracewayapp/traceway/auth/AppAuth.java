package com.tracewayapp.traceway.auth;

import com.tracewayapp.traceway.http.HttpException;
import com.tracewayapp.traceway.accounts.Models.ActivePat;
import com.tracewayapp.traceway.accounts.PersonalAccessTokenRepository;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.middleware.Bodies;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

/**
 * {@code middleware.UseAppAuth}: the dashboard API's authentication. Accepts a dashboard JWT, a personal access
 * token ({@code twp_}/{@code tww_}) or an agent access JWT; agent credentials go through {@link AgentGate}.
 * The body of every dashboard route is capped at 8 MB here.
 */
@Singleton
public final class AppAuth {
    static final Duration PAT_TOUCH_INTERVAL = Duration.ofMinutes(1);
    /** An unscoped JWT that lives this long or less predates scopes and is held to read access. */
    static final Duration LEGACY_AGENT_TOKEN_LIFETIME = Duration.ofHours(1);

    private final AgentGate agentGate;
    private final PersonalAccessTokenRepository personalAccessTokenRepository;
    private final Db db;
    private final Jwt jwt;

    @Inject
    AppAuth(AgentGate agentGate, PersonalAccessTokenRepository personalAccessTokenRepository, Db db, Jwt jwt) {
        this.agentGate = agentGate;
        this.personalAccessTokenRepository = personalAccessTokenRepository;
        this.db = db;
        this.jwt = jwt;
    }

    public void authenticate(Ctx c) throws Exception {
        c.limitBody(Bodies.MAX_TRANSACTIONAL_BODY_BYTES);
        String header = c.header("Authorization");
        if (!header.startsWith("Bearer ")) {
            throw HttpException.empty(401);
        }
        BearerIdentity identity;
        try {
            identity = authenticateBearer(header.substring("Bearer ".length()));
        } catch (RuntimeException e) {
            c.abortWithError(500, new IllegalStateException("bearer auth failed: " + e.getMessage(), e));
            return;
        }
        if (identity == null) {
            throw HttpException.empty(401);
        }
        c.set(AuthContext.USER_ID, identity.userId());
        c.set(AuthContext.USER_EMAIL, identity.email());
        c.set(AuthContext.BEARER_IDENTITY, identity);
        if (identity.isAgent()) {
            agentGate.authorize(c, identity);
            return;
        }
        c.next();
    }

    /** {@code AuthenticateBearer}: null for an invalid credential. Also used by the MCP mounts. */
    public BearerIdentity authenticateBearer(String token) {
        if (token.startsWith("twp_") || token.startsWith("tww_")) {
            Optional<ActivePat> pat = db.main().withHandle(h -> personalAccessTokenRepository.findActiveByToken(h, token));
            if (pat.isEmpty()) {
                return null;
            }
            touch(pat.get());
            ActivePat p = pat.get();
            return new BearerIdentity(p.userId(), p.email(), null, p.scope(), BearerIdentity.PAT, p.id());
        }
        Jwt.Claims claims = jwt.validate(token);
        if (claims == null) {
            return null;
        }
        if (!claims.scope().isEmpty()) {
            return new BearerIdentity(claims.userId(), claims.email(), claims.expiresAt(), claims.scope(),
                    BearerIdentity.OAUTH, claims.clientId());
        }
        if (claims.expiresAt() != null && claims.issuedAt() != null
                && Duration.between(claims.issuedAt(), claims.expiresAt()).compareTo(LEGACY_AGENT_TOKEN_LIFETIME) <= 0) {
            return new BearerIdentity(claims.userId(), claims.email(), claims.expiresAt(), Scopes.READ,
                    BearerIdentity.OAUTH, "");
        }
        return new BearerIdentity(claims.userId(), claims.email(), claims.expiresAt(), "", BearerIdentity.SESSION, "");
    }

    /** last_used_at, at most once a minute per token and off the request path. */
    private void touch(ActivePat pat) {
        Instant now = Instant.now();
        if (pat.lastUsedAt() != null && Duration.between(pat.lastUsedAt(), now).compareTo(PAT_TOUCH_INTERVAL) < 0) {
            return;
        }
        Thread.ofVirtual().name("pat-touch").start(() -> {
            try {
                db.transaction(tx -> {
                    personalAccessTokenRepository.touchLastUsed(tx, pat.id(), now);
                    return null;
                });
            } catch (RuntimeException e) {
                Log.error("touch personal access token", e);
            }
        });
    }

    public static int userId(Ctx c) {
        return AuthContext.userId(c);
    }
}
