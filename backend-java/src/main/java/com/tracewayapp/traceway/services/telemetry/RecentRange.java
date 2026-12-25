package com.tracewayapp.traceway.services.telemetry;

import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.util.TimeText;
import java.time.Duration;
import java.time.Instant;

/** The time a chart covers: the last day, as far as the request does not say otherwise. */
public record RecentRange(Instant from, Instant to) {
    private static final Duration DEFAULT = Duration.ofHours(24);

    /** @param from RFC 3339, or {@code ""} for the default */
    public static RecentRange of(String from, String to) {
        Instant now = Instant.now();
        return new RecentRange(from.isEmpty() ? now.minus(DEFAULT) : time(from, "Invalid fromDate"),
                to.isEmpty() ? now : time(to, "Invalid toDate"));
    }

    private static Instant time(String text, String refusal) {
        return TimeText.read(text).orElseThrow(() -> ApiException.badRequest(refusal));
    }
}
