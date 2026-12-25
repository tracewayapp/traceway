package com.tracewayapp.traceway.models.metrics;

import java.time.Instant;
import java.util.UUID;

/** The type, unit and description of a metric a project sent. */
public record RegisteredMetric(int id, UUID projectId, String name, String metricType, String unit, String description,
        Instant createdAt) {

    public RegisteredMetric edited(String metricType, String unit, String description) {
        return new RegisteredMetric(id, projectId, name, metricType, unit, description, createdAt);
    }
}
