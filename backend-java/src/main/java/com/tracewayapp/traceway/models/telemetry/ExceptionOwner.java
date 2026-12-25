package com.tracewayapp.traceway.models.telemetry;

import java.time.Instant;
import java.util.UUID;

/**
 * The request, task run or LLM call an exception happened in: the one whose span it was recorded on, or the nearest above.
 * Ingest stores the exception's trace and span and nothing more, so this is worked out when somebody looks.
 */
public record ExceptionOwner(String traceType, UUID id, String name, int statusCode, long duration, Instant recordedAt,
        String traceId) {}
