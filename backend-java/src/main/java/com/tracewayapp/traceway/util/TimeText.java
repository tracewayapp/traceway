package com.tracewayapp.traceway.util;

import com.tracewayapp.traceway.json.Json;
import java.time.Instant;
import java.util.Optional;

/** Times that a request carries as text, because an empty one has a meaning of its own. */
public final class TimeText {
    private TimeText() {}

    /** Empty for what is not an RFC 3339 timestamp. */
    public static Optional<Instant> read(String text) {
        try {
            return Optional.of(Json.parseTime(text).toInstant());
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }
}
