package com.tracewayapp.traceway.models.telemetry;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/** What one stack with one set of labels counted in a {@link Profile}. */
public record ProfileSample(UUID projectId, UUID profileId, String serviceName, String type, String unit, boolean gauge,
        Instant start, Instant end, long stackHash, long value, Map<String, String> labels, String serverName, String appVersion) {}
