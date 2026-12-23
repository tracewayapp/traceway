package com.tracewayapp.traceway.oncall;

import java.time.Instant;

/** One contiguous stretch of a single person being on call. {@code layerId} is empty for an override. */
public record Shift(int userId, String layerId, Instant start, Instant end, boolean isOverride) {
    Shift between(Instant from, Instant to) {
        return new Shift(userId, layerId, from, to, isOverride);
    }

    boolean covers(Instant at) {
        return !start.isAfter(at) && end.isAfter(at);
    }
}
