package com.tracewayapp.traceway.dto.dashboards;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import java.time.Instant;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * What a share link shows and how long it lasts. A field it does not know is an error, since a filter that was misspelled
 * would show more than it should.
 *
 * @param from null, as {@code to}, for a range that ends when the link is made or opened
 * @param expiresAt an alternative to {@code expiresInDays}
 */
public record EmbedLinkRequest(@Nullable Instant from, @Nullable Instant to, @Nullable Map<String, String> tagFilters,
        @Nullable Instant expiresAt, @Nullable Long expiresInDays) {
    /** How a client written in Go sends a time that was not set. */
    private static final Instant UNSET = Instant.parse("0001-01-01T00:00:00Z");
    public static final EmbedLinkRequest NONE = new EmbedLinkRequest(null, null, null, null, null);

    public EmbedLinkRequest {
        from = UNSET.equals(from) ? null : from;
        to = UNSET.equals(to) ? null : to;
    }

    @JsonAnySetter
    void refuse(String field, Object value) {
        throw new IllegalArgumentException("unknown field " + field);
    }
}
