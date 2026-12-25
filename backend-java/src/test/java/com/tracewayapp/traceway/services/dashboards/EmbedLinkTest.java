package com.tracewayapp.traceway.services.dashboards;

import com.tracewayapp.traceway.app.Parts;
import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.security.Jwt;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EmbedLinkTest {
    private static final Instant NOW = Instant.now().truncatedTo(ChronoUnit.SECONDS);
    private static final EmbedView YESTERDAY =
            new EmbedView(NOW.minus(Duration.ofDays(2)), NOW.minus(Duration.ofDays(1)), Map.of("account", "one"));

    private final Jwt jwt = Parts.of(new Config(Storage.SQLITE, name -> name.equals("JWT_SECRET")
            ? "a signing key of tests, long enough to use" : ""), Db.of(Storage.SQLITE, null, null, null)).get(Jwt.class);

    private static EmbedLink link(Instant expiresAt, boolean rolling) {
        return new EmbedLink(7, UUID.fromString("5b8e1a2f-3c4d-4e5f-8a9b-0c1d2e3f4a5b"), YESTERDAY, expiresAt, rolling);
    }

    @Test
    void theTokenSaysWhatTheLinkShows() {
        EmbedLink link = link(NOW.plusSeconds(300), false);
        String uuid = link.dashboardUuid().toString();
        assertEquals(Optional.of(link), EmbedLink.verified(jwt, link.token(jwt), uuid));
        assertEquals(link, link.opened());
        assertEquals(Optional.empty(), EmbedLink.verified(jwt, link.token(jwt), UUID.randomUUID().toString()));
        assertEquals(Optional.empty(), EmbedLink.verified(jwt, link.token(jwt), ""));
        assertEquals(Optional.empty(), EmbedLink.verified(jwt, "a.b.c", uuid));
    }

    @Test
    void anExpiredLinkOpensNothing() {
        EmbedLink link = link(NOW.minusSeconds(1), false);
        assertEquals(Optional.empty(), EmbedLink.verified(jwt, link.token(jwt), link.dashboardUuid().toString()));
        assertEquals(0, link.secondsLeft());
    }

    /** The widgets of an open page all read the range that was current when it opened. */
    @Test
    void aRollingLinkShowsTheRangeBeforeItIsOpened() {
        EmbedLink opened = link(NOW.plusSeconds(300), true).opened();
        assertEquals(Duration.ofDays(1), Duration.between(opened.view().from(), opened.view().to()));
        assertTrue(Duration.between(opened.view().to(), Instant.now()).toMinutes() < 5);
        assertEquals(opened.view(), opened.pinned().opened().view());
    }
}
