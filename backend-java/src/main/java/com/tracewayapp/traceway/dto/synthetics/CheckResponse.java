package com.tracewayapp.traceway.dto.synthetics;

import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.synthetics.SyntheticCheck;
import java.time.Instant;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** A monitor with its state, whose times are null before the first run and the first change. */
public record CheckResponse(int id, UUID projectId, String name, String checkType, boolean enabled, int intervalSeconds,
        int timeoutSeconds, RawJson config, int failureThreshold, String currentStatus, int consecutiveFailures,
        @Nullable Instant lastRunAt, @Nullable Instant lastStateChangeAt, Instant nextRunAt, Instant createdAt,
        Instant updatedAt) {

    public static CheckResponse of(SyntheticCheck check) {
        return new CheckResponse(check.id(), check.projectId(), check.name(), check.checkType(), check.enabled(),
                check.intervalSeconds(), check.timeoutSeconds(), check.config(), check.failureThreshold(), check.currentStatus(),
                check.consecutiveFailures(), check.lastRunAt(), check.lastStateChangeAt(), check.nextRunAt(), check.createdAt(),
                check.updatedAt());
    }
}
