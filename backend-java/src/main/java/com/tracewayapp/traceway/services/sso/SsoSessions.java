package com.tracewayapp.traceway.services.sso;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.json.Json;
import com.tracewayapp.traceway.repositories.transactional.OAuthSessionRepository;
import com.tracewayapp.traceway.util.AuthTokens;
import com.tracewayapp.traceway.util.UrlText;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;

/**
 * The sign-ins that are under way, between the redirect to the provider and its callback. The browser's cookie holds only the
 * sealed id of a row, and the row survives a restart of the server or a callback that another replica answers. That replica may
 * be a Go server while an installation moves from one to the other, so both are written as its {@code gothic} writes them: per
 * provider the address the browser was sent to, which has the {@code state} to expect back.
 */
@Component
class SsoSessions {
    static final String COOKIE = "_gothic_session";
    static final Duration LIFETIME = Duration.ofMinutes(10);
    private static final int ID_BYTES = 32;
    private static final TypeReference<Map<String, Object>> STARTED = new TypeReference<>() {};

    private final Sealer sealer;
    private final OAuthSessionRepository oauthSessionRepository;

    SsoSessions(Config config, OAuthSessionRepository oauthSessionRepository) {
        this.sealer = new Sealer(COOKIE, config.security().sessionSecret());
        this.oauthSessionRepository = oauthSessionRepository;
    }

    /** @param started what is under way per provider: one browser may have started several sign-ins */
    private record Session(String id, Map<String, byte[]> started) {}

    /**
     * Expects the browser back from a provider.
     *
     * @param cookie  the browser's cookie, {@code ""} without one
     * @param address where the browser is sent to
     * @return the new value of the cookie
     */
    @Transactional
    public String remember(String cookie, String provider, String address) {
        Instant now = Instant.now();
        Session session = find(cookie, now)
                .orElseGet(() -> new Session(HexFormat.of().formatHex(AuthTokens.randomBytes(ID_BYTES)), Map.of()));
        Map<String, byte[]> started = new TreeMap<>(session.started());
        started.put(goName(provider), zip(Json.encodeString(Map.of("AuthURL", address))));
        oauthSessionRepository.save(session.id(), sealer.seal(Gob.encode(started), now).getBytes(StandardCharsets.US_ASCII),
                now.plus(LIFETIME));
        return sealer.seal(Gob.encode(session.id()), now);
    }

    /**
     * The state to expect from a provider. The browser's session is over with that, however the sign-in ends.
     *
     * @return empty when the browser started no sign-in with the provider, or too long ago
     */
    @Transactional
    public Optional<String> take(String cookie, String provider) {
        Optional<Session> session = find(cookie, Instant.now()).filter(found -> found.started().containsKey(goName(provider)));
        session.ifPresent(found -> oauthSessionRepository.delete(found.id()));
        return session.flatMap(found -> state(found.started().get(goName(provider))));
    }

    private Optional<Session> find(String cookie, Instant now) {
        return open(cookie, now, Gob::decodeText).flatMap(id -> oauthSessionRepository.find(id, now)
                .flatMap(row -> open(new String(row, StandardCharsets.US_ASCII), now, Gob::decodeMap))
                .map(started -> new Session(id, started)));
    }

    private <T> Optional<T> open(String sealed, Instant now, Function<byte[], T> decode) {
        try {
            return sealer.open(sealed, now).map(decode);
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    /** @param started what is kept of one sign-in: the zipped JSON of the provider's session */
    static Optional<String> state(byte[] started) {
        try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(started))) {
            URI address = URI.create(String.valueOf(Json.decode(in.readAllBytes(), STARTED).get("AuthURL")));
            return UrlText.parseQuery(String.valueOf(address.getRawQuery())).getOrDefault("state", List.of()).stream().findFirst();
        } catch (IOException | IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    private static byte[] zip(String text) {
        ByteArrayOutputStream zipped = new ByteArrayOutputStream();
        try (GZIPOutputStream out = new GZIPOutputStream(zipped)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return zipped.toByteArray();
    }

    private static String goName(String provider) {
        return provider.equals("oidc") ? "openid-connect" : provider;
    }
}
