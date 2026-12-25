package com.tracewayapp.traceway.models.telemetry;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** A call stack samples point at by its hash, stored once for each service. {@code stack} is root first. */
public record ProfileStack(UUID projectId, String serviceName, long stackHash, List<String> stack, Instant lastSeen) {}
