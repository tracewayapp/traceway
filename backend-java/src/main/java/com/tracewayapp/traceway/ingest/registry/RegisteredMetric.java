package com.tracewayapp.traceway.ingest.registry;

import java.time.Instant;
import java.util.UUID;

/** A row of metric_registry. */
public record RegisteredMetric(int id, UUID projectId, String name, String metricType, String unit, String description, Instant createdAt) {}
