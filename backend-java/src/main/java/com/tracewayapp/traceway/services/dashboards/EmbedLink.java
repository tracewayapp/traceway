package com.tracewayapp.traceway.services.dashboards;

import com.tracewayapp.traceway.json.Json;
import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.security.Jwt;
import com.tracewayapp.traceway.util.Uuid5;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;

/**
 * A share link of a dashboard, which is a signed token. Nothing is stored, so a link cannot be revoked on its own, and links
 * are out in the world: a change to the claims breaks them.
 *
 * @param rolling the range ends when the link is opened instead of when it was made
 */
record EmbedLink(int dashboardId, UUID projectId, EmbedView view, Instant expiresAt, boolean rolling) {
    private static final String AUDIENCE = "traceway-dashboard-embed";

    private record Claims(@OmitEmpty boolean rolling, int dashboardId, UUID projectId, @Nullable Instant from,
            @Nullable Instant to, @OmitEmpty @Nullable Map<String, String> tagFilters, String sub, @Nullable List<String> aud,
            @Nullable Long exp, @Nullable Long iat) {

        /** Whether the token was made for this and says all a link needs. */
        private boolean areFor(String dashboardUuid) {
            return !dashboardUuid.isEmpty() && sub.equals(dashboardUuid) && aud != null && aud.contains(AUDIENCE)
                    && exp != null && from != null && to != null;
        }
    }

    /** The public name of a dashboard as one project shows it. */
    UUID dashboardUuid() {
        return Uuid5.of(projectId, String.valueOf(dashboardId).getBytes(StandardCharsets.UTF_8));
    }

    /** The viewer's clock decides nothing: one that runs minutes ahead would treat a fresh link as expired. */
    long secondsLeft() {
        return Math.max(0, expiresAt.getEpochSecond() - Instant.now().getEpochSecond());
    }

    String token(Jwt jwt) {
        return Jwt.sign(jwt.derivedKey(AUDIENCE), Json.encodeString(new Claims(rolling, dashboardId, projectId, view.from(),
                view.to(), view.tagFilters(), dashboardUuid().toString(), List.of(AUDIENCE), expiresAt.getEpochSecond(),
                Instant.now().getEpochSecond())));
    }

    /** The link as somebody opens it now, over the range that is current. */
    EmbedLink opened() {
        return rolling ? new EmbedLink(dashboardId, projectId, view.rolledForward(), expiresAt, true) : this;
    }

    /** The same link for the range it has at the moment, whenever it is opened. */
    EmbedLink pinned() {
        return new EmbedLink(dashboardId, projectId, view, expiresAt, false);
    }

    /** The link a token stands for, when it is valid now and names this dashboard. */
    static Optional<EmbedLink> verified(Jwt jwt, String token, String dashboardUuid) {
        byte[] signed = Jwt.verified(jwt.derivedKey(AUDIENCE), token);
        if (signed == null) {
            return Optional.empty();
        }
        Claims claims;
        try {
            claims = Json.decode(signed, Claims.class);
        } catch (JacksonException e) {
            return Optional.empty();
        }
        if (!claims.areFor(dashboardUuid) || !Instant.now().isBefore(Instant.ofEpochSecond(claims.exp))) {
            return Optional.empty();
        }
        return Optional.of(new EmbedLink(claims.dashboardId, claims.projectId,
                new EmbedView(claims.from, claims.to, claims.tagFilters), Instant.ofEpochSecond(claims.exp), claims.rolling));
    }
}
