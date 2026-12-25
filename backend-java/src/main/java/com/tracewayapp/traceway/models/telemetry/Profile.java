package com.tracewayapp.traceway.models.telemetry;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/** One type of measurement of an uploaded profile. {@code storageKey} names the archived upload, empty for none. */
public record Profile(UUID id, UUID projectId, Instant recordedAt, Duration duration, String serviceName, String type,
        String unit, boolean gauge, long sampleCount, long totalValue, String serverName, String appVersion, String storageKey) {
    public Profile withStorageKey(String key) {
        return new Profile(id, projectId, recordedAt, duration, serviceName, type, unit, gauge, sampleCount, totalValue,
                serverName, appVersion, key);
    }
}
