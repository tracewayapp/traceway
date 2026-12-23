package com.tracewayapp.traceway.monitors.model;

import com.tracewayapp.traceway.json.RawJson;

import java.time.Instant;
import java.util.UUID;

/** A monitor: its settings and its current state. */
public record SyntheticCheck(int id, UUID projectId, String name, String checkType, boolean enabled, int intervalSeconds,
                             int timeoutSeconds, RawJson config, int failureThreshold, String currentStatus,
                             int consecutiveFailures, Instant lastRunAt, Instant lastStateChangeAt, Instant nextRunAt,
                             Instant createdAt, Instant updatedAt) {
    public SyntheticCheck withId(int newId) {
        return new SyntheticCheck(newId, projectId, name, checkType, enabled, intervalSeconds, timeoutSeconds, config,
                failureThreshold, currentStatus, consecutiveFailures, lastRunAt, lastStateChangeAt, nextRunAt, createdAt, updatedAt);
    }
}
