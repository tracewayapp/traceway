package com.tracewayapp.traceway.models.telemetry;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/** What an ingest knows about a session; an existing row keeps an end and a duration the upsert does not carry. */
public record SessionUpsert(
        UUID id,
        UUID projectId,
        Instant startedAt,
        Instant endedAt,
        long duration,
        String clientIP,
        Map<String, String> attributes,
        String appVersion,
        String serverName,
        String traceId) {}
