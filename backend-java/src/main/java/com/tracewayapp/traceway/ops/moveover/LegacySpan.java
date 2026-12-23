package com.tracewayapp.traceway.ops.moveover;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/** A row of the old spans table, which named the endpoint, task or AI call a span ran in instead of its trace. */
record LegacySpan(
        UUID projectId,
        UUID id,
        UUID ownerId,
        String parentSpanId,
        String name,
        Instant startTime,
        long duration,
        Instant recordedAt,
        Map<String, String> attributes) {}
