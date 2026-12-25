package com.tracewayapp.traceway.models.oncall;

import java.time.Instant;
import org.jspecify.annotations.Nullable;

/** Somebody standing in on a schedule, whoever the rotation names. The latest created wins where two overlap. */
public record OncallOverride(int id, int scheduleId, int userId, Instant startAt, Instant endAt, @Nullable Integer createdBy,
        Instant createdAt) {

    public OncallOverride withId(int id) {
        return new OncallOverride(id, scheduleId, userId, startAt, endAt, createdBy, createdAt);
    }
}
