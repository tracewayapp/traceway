package com.tracewayapp.traceway.dashboards;

import com.tracewayapp.traceway.auth.Jwt;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.util.Uuid5;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * A share link of a dashboard: a signed token, byte-compatible with the Go server's. Nothing is stored, so a link cannot be
 * revoked on its own.
 *
 * @param rolling the range ends when the link is opened instead of when it was made
 */
record EmbedLink(int dashboardId, UUID projectId, EmbedView view, Instant expiresAt, boolean rolling) {
    private static final String AUDIENCE = "traceway-dashboard-embed";

    private record Claims(@OmitEmpty boolean rolling, int dashboardId, UUID projectId, Instant from, Instant to,
                          @OmitEmpty Map<String, String> tagFilters, String sub, List<String> aud, Long exp, Long iat) {}

    /** The public name of a dashboard as one project shows it. */
    UUID dashboardUuid() {
        return Uuid5.of(projectId, String.valueOf(dashboardId).getBytes(StandardCharsets.UTF_8));
    }

    /** The viewer's clock decides nothing: one that runs minutes ahead would treat a fresh link as expired. */
    long secondsLeft() {
        return Math.max(0, expiresAt.getEpochSecond() - Instant.now().getEpochSecond());
    }

    String token(Jwt jwt) {
        return Jwt.sign(jwt.derivedKey(AUDIENCE), GoJson.encodeString(new Claims(rolling, dashboardId, projectId, view.from(),
                view.to(), view.tagFilters(), dashboardUuid().toString(), List.of(AUDIENCE), expiresAt.getEpochSecond(),
                Instant.now().getEpochSecond())));
    }

    EmbedLink withView(EmbedView other, boolean stillRolling) {
        return new EmbedLink(dashboardId, projectId, other, expiresAt, stillRolling);
    }

    /** Null unless the token is valid now and names this dashboard. */
    static EmbedLink verified(Jwt jwt, String token, String dashboardUuid) {
        byte[] signed = Jwt.verified(jwt.derivedKey(AUDIENCE), token);
        if (signed == null || dashboardUuid.isEmpty()) {
            return null;
        }
        Claims claims;
        try {
            claims = GoJson.decode(signed, Claims.class);
        } catch (IOException e) {
            return null;
        }
        if (claims.exp == null || !claims.sub.equals(dashboardUuid) || claims.aud == null || !claims.aud.contains(AUDIENCE)
                || claims.from == null || claims.to == null) {
            return null;
        }
        Instant expiresAt = Instant.ofEpochSecond(claims.exp);
        return Instant.now().isBefore(expiresAt) ? new EmbedLink(claims.dashboardId, claims.projectId,
                new EmbedView(claims.from, claims.to, claims.tagFilters), expiresAt, claims.rolling) : null;
    }
}
