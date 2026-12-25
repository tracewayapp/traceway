package com.tracewayapp.traceway.dto.oncall;

import com.tracewayapp.traceway.models.oncall.OncallOverride;
import java.time.Instant;
import org.jspecify.annotations.Nullable;

/** Somebody standing in on a schedule, whoever the rotation names. */
public record OverrideResponse(int id, int scheduleId, int userId, Instant startAt, Instant endAt, @Nullable Integer createdBy,
        Instant createdAt) {

    public static OverrideResponse of(OncallOverride override) {
        return new OverrideResponse(override.id(), override.scheduleId(), override.userId(), override.startAt(), override.endAt(),
                override.createdBy(), override.createdAt());
    }
}
