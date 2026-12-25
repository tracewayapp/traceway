package com.tracewayapp.traceway.models.notifications;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/** The columns of an {@code exceptions_v2} row an alert describes it with. Ids are the stored hex forms. */
public record ReportedException(UUID id, UUID projectId, String traceId, String spanId, String exceptionHash,
        String stackTrace, Instant recordedAt, Map<String, String> attributes, String appVersion, String serverName) {}
