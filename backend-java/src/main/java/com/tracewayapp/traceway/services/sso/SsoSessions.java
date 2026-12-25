package com.tracewayapp.traceway.services.sso;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.json.Json;
import com.tracewayapp.traceway.repositories.transactional.OAuthSessionRepository;
import com.tracewayapp.traceway.util.AuthTokens;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;

/**
 * The {@code state} each started sign-in expects back, between the redirect to the provider and its callback. The
 * browser's cookie holds only the sealed id of the row, and the row survives a restart of the server or a callback
 * that another replica answers.
 */
@Component
class SsoSessions {
    static final Duration LIFETIME = Duration.ofMinutes(10);
    private static final int ID_BYTES = 32;
    private static final TypeReference<Map<String, String>> STATES = new TypeReference<>() {};

    private final Sealer sealer;
    private final OAuthSessionRepository oauthSessionRepository;

    SsoSessions(Config config, OAuthSessionRepository oauthSessionRepository) {
        this.sealer = new Sealer(config.security().sessionSecret());
        this.oauthSessionRepository = oauthSessionRepository;
    }

    /** @param states the expected state per provider: one browser may have started several sign-ins */
    private record Session(String id, Map<String, String> states) {}

    /**
     * Expects a state back from a provider.
     *
     * @param cookie the browser's cookie, {@code ""} without one
     * @return the new value of the cookie
     */
    @Transactional
    public String remember(String cookie, String provider, String state) {
        Session session = find(cookie)
                .orElseGet(() -> new Session(HexFormat.of().formatHex(AuthTokens.randomBytes(ID_BYTES)), Map.of()));
        Map<String, String> states = new TreeMap<>(session.states());
        states.put(provider, state);
        String sealed = sealer.seal("session", Json.encodeString(states));
        oauthSessionRepository.save(session.id(), sealed.getBytes(StandardCharsets.UTF_8), Instant.now().plus(LIFETIME));
        return sealer.seal("cookie", session.id());
    }

    /**
     * The state to expect from a provider. The browser's session is over with that, however the sign-in ends.
     *
     * @return empty when the browser started no sign-in with the provider, or too long ago
     */
    @Transactional
    public Optional<String> take(String cookie, String provider) {
        Optional<Session> session = find(cookie).filter(found -> found.states().containsKey(provider));
        session.ifPresent(found -> oauthSessionRepository.delete(found.id()));
        return session.map(found -> found.states().get(provider));
    }

    private Optional<Session> find(String cookie) {
        return sealer.open("cookie", cookie).flatMap(id -> oauthSessionRepository.find(id, Instant.now())
                .flatMap(sealed -> sealer.open("session", new String(sealed, StandardCharsets.UTF_8)))
                .map(states -> new Session(id, Json.decode(states.getBytes(StandardCharsets.UTF_8), STATES))));
    }
}
