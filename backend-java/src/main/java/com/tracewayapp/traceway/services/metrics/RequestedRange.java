package com.tracewayapp.traceway.services.metrics;

import com.tracewayapp.traceway.json.Json;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/** The range a page asks for. A time that is missing or cannot be read is the one the page starts with. */
final class RequestedRange {
    private RequestedRange() {}

    /** @param length how far back the page looks by itself */
    static Window of(UUID projectId, String from, String to, Instant now, Duration length) {
        return new Window(projectId, time(from, now.minus(length)), time(to, now));
    }

    private static Instant time(String text, Instant otherwise) {
        try {
            return text.isEmpty() ? otherwise : Json.parseTime(text).toInstant();
        } catch (IllegalArgumentException e) {
            return otherwise;
        }
    }
}
