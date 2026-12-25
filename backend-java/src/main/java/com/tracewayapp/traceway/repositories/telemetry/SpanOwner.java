package com.tracewayapp.traceway.repositories.telemetry;

import java.util.UUID;

/** The identity of a stored span. */
public record SpanOwner(UUID projectId, String traceId, String spanId) {}
