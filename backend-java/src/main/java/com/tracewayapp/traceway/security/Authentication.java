package com.tracewayapp.traceway.security;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.accounts.ActivePat;
import com.tracewayapp.traceway.repositories.transactional.PersonalAccessTokenRepository;
import com.tracewayapp.traceway.web.ApiRequest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Optional;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;

/**
 * Finds out who a bearer credential belongs to. It is the session of the dashboard, a personal access token ({@code twp_},
 * {@code tww_}) or the short-lived access token of the CLI and of MCP clients.
 */
@Component
public class Authentication {
    private static final String BEARER = "Bearer ";
    private static final String BASIC = "Basic ";
    private static final Duration TOUCH_INTERVAL = Duration.ofMinutes(1);
    /** A JWT without a scope that lives this long or less is from before there were scopes, and may only read. */
    private static final Duration UNSCOPED_AGENT_LIFETIME = Duration.ofHours(1);

    private final PersonalAccessTokenRepository personalAccessTokenRepository;
    private final Db db;
    private final Jwt jwt;

    Authentication(PersonalAccessTokenRepository personalAccessTokenRepository, Db db, Jwt jwt) {
        this.personalAccessTokenRepository = personalAccessTokenRepository;
        this.db = db;
        this.jwt = jwt;
    }

    void authenticate(ApiRequest request) {
        signIn(request, bearer(request));
    }

    /** Takes the token as the password of Basic credentials too. */
    void authenticateBasic(ApiRequest request) {
        signIn(request, password(request.header(HttpHeaders.AUTHORIZATION)).orElseGet(() -> bearer(request)));
    }

    private void signIn(ApiRequest request, String token) {
        BearerIdentity identity = identify(token).orElseThrow(() -> ApiException.empty(401));
        request.setAttribute(Caller.IDENTITY, identity);
        request.setAttribute(Caller.USER_ID, identity.userId());
    }

    /** The password of Basic credentials, empty for any other kind of credential and for one that cannot be read. */
    static Optional<String> password(String authorization) {
        if (!authorization.regionMatches(true, 0, BASIC, 0, BASIC.length())) {
            return Optional.empty();
        }
        String credentials;
        try {
            credentials = new String(Base64.getDecoder().decode(authorization.substring(BASIC.length())), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
        return Optional.of(credentials.substring(credentials.indexOf(':') + 1))
                .filter(password -> credentials.contains(":") && !password.isEmpty());
    }

    /** The bearer token of a request, which is answered 401 without one. */
    static String bearer(ApiRequest request) {
        String authorization = request.header(HttpHeaders.AUTHORIZATION);
        if (!authorization.startsWith(BEARER)) {
            throw ApiException.empty(401);
        }
        return authorization.substring(BEARER.length());
    }

    /** Nobody, for a credential that is unknown, expired or revoked. */
    public Optional<BearerIdentity> identify(String token) {
        if (token.startsWith("twp_") || token.startsWith("tww_")) {
            Optional<ActivePat> found = personalAccessTokenRepository.findActiveByToken(token);
            found.ifPresent(this::touch);
            return found.map(pat -> new BearerIdentity(pat.userId(), pat.email(), null, pat.scope(), BearerIdentity.PAT, pat.id()));
        }
        return Optional.ofNullable(jwt.validate(token)).map(Authentication::identityOf);
    }

    private static BearerIdentity identityOf(Jwt.Claims claims) {
        if (!claims.scope().isEmpty()) {
            return new BearerIdentity(claims.userId(), claims.email(), claims.expiresAt(), claims.scope(), BearerIdentity.OAUTH,
                    claims.clientId());
        }
        boolean agent = claims.expiresAt() != null && claims.issuedAt() != null
                && Duration.between(claims.issuedAt(), claims.expiresAt()).compareTo(UNSCOPED_AGENT_LIFETIME) <= 0;
        return new BearerIdentity(claims.userId(), claims.email(), claims.expiresAt(), agent ? Scopes.READ : "",
                agent ? BearerIdentity.OAUTH : BearerIdentity.SESSION, "");
    }

    /** Notes when a token was last used, at most once a minute and without making the request wait. */
    private void touch(ActivePat pat) {
        Instant now = Instant.now();
        if (pat.lastUsedAt() != null && Duration.between(pat.lastUsedAt(), now).compareTo(TOUCH_INTERVAL) < 0) {
            return;
        }
        Thread.ofVirtual().name("pat-touch").start(() -> {
            try {
                db.transaction(() -> {
                    personalAccessTokenRepository.touchLastUsed(pat.id(), now);
                    return null;
                });
            } catch (RuntimeException e) {
                Log.error("touch personal access token", e);
            }
        });
    }
}
