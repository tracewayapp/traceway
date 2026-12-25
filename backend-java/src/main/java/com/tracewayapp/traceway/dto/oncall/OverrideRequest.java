package com.tracewayapp.traceway.dto.oncall;

import java.time.Instant;

/** Who stands in on a schedule, and for how long. A time that is missing is the year 1, so the other rules refuse it. */
public record OverrideRequest(int userId, Instant startAt, Instant endAt) {
    private static final Instant MISSING = Instant.parse("0001-01-01T00:00:00Z");

    public OverrideRequest {
        startAt = startAt == null ? MISSING : startAt;
        endAt = endAt == null ? MISSING : endAt;
    }
}
