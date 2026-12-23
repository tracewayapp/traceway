package com.tracewayapp.traceway.telemetry.model;

import com.tracewayapp.traceway.json.OmitEmpty;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * A row of exceptions_v2. {@code traceType} is set when it is known without a lookup: native clients say it, and an
 * exception on a promoted span has that span's kind.
 */
public record ExceptionStackTrace(
        UUID id,
        UUID projectId,
        String traceId,
        String spanId,
        String traceType,
        String exceptionHash,
        String stackTrace,
        Instant recordedAt,
        Map<String, String> attributes,
        String appVersion,
        String serverName,
        boolean isMessage,
        @OmitEmpty UUID sessionId) {}
