package com.tracewayapp.traceway.models.telemetry;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/** A row of metric_points. */
public record MetricPoint(UUID projectId, String name, double value, Map<String, String> tags, Instant recordedAt) {}
