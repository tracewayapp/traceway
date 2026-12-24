package com.tracewayapp.traceway.agentauth.sso;

import com.fasterxml.jackson.core.type.TypeReference;
import com.tracewayapp.traceway.accounts.AuthTokens;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.json.GoJson;
import org.jdbi.v3.core.Handle;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * The {@code state} each started sign-in expects back, between the redirect to the provider and its callback. The
 * browser's cookie holds only the sealed id of the row, and the row survives a restart of the server or a callback
 * that another replica answers.
 */
final class SsoSessions {
    static final String COOKIE = "_gothic_session";
    private static final Duration TTL = Duration.ofMinutes(10);
    private static final DateTimeFormatter COOKIE_TIME = DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).withZone(ZoneOffset.UTC);

    private final Sealer sealer;
    private final String cookieAttributes;
    private final OAuthSessionRepository repository;

    SsoSessions(String secret, boolean secureCookies, OAuthSessionRepository repository) {
        this.repository = repository;
        this.sealer = new Sealer(secret);
        this.cookieAttributes = "; HttpOnly" + (secureCookies ? "; Secure" : "") + "; SameSite=Lax";
    }

    /** @param states the expected state per provider: one browser may have started several sign-ins */
    record Session(String id, Map<String, String> states) {}

    /** The browser's session, empty when there is none or it has expired. */
    Optional<Session> find(Ctx c, Handle tx) {
        return cookie(c).flatMap(v -> sealer.open("cookie", v)).flatMap(id ->
                repository.find(tx, id, Instant.now())
                        .flatMap(data -> sealer.open("session", new String(data, StandardCharsets.UTF_8)))
                        .map(json -> new Session(id, states(json))));
    }

    void remember(Ctx c, Handle tx, String provider, String state) {
        Session session = find(c, tx).orElseGet(() -> new Session(HexFormat.of().formatHex(AuthTokens.randomBytes(32)), Map.of()));
        Map<String, String> states = new TreeMap<>(session.states());
        states.put(provider, state);
        Instant expires = Instant.now().plus(TTL);
        String data = sealer.seal("session", GoJson.encodeString(states));
        repository.save(tx, session.id(), data.getBytes(StandardCharsets.UTF_8), expires);
        setCookie(c, sealer.seal("cookie", session.id()), expires, TTL.toSeconds());
    }

    void forget(Ctx c, Handle tx, Session session) {
        repository.delete(tx, session.id());
        setCookie(c, "", Instant.ofEpochSecond(1), 0);
    }

    private void setCookie(Ctx c, String value, Instant expires, long maxAge) {
        c.header("Set-Cookie", COOKIE + "=" + value + "; Path=/; Expires=" + COOKIE_TIME.format(expires) + "; Max-Age=" + maxAge + cookieAttributes);
    }

    private static Optional<String> cookie(Ctx c) {
        for (String header : c.headerValues("Cookie")) {
            for (String pair : header.split(";")) {
                String p = pair.strip();
                if (p.startsWith(COOKIE + "=")) {
                    return Optional.of(p.substring(COOKIE.length() + 1));
                }
            }
        }
        return Optional.empty();
    }

    private static Map<String, String> states(String json) {
        try {
            return GoJson.decode(json.getBytes(StandardCharsets.UTF_8), new TypeReference<Map<String, String>>() {});
        } catch (IOException e) {
            throw new IllegalStateException("a sealed session is not JSON", e);
        }
    }
}
