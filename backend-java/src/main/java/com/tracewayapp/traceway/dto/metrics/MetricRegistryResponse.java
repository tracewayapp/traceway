package com.tracewayapp.traceway.dto.metrics;

import com.tracewayapp.traceway.models.metrics.RegisteredMetric;
import java.time.Instant;
import java.util.UUID;

/** What is known about a metric of a project. */
public record MetricRegistryResponse(int id, UUID projectId, String name, String metricType, String unit, String description,
        Instant createdAt) {

    public static MetricRegistryResponse of(RegisteredMetric metric) {
        return new MetricRegistryResponse(metric.id(), metric.projectId(), metric.name(), metric.metricType(), metric.unit(),
                metric.description(), metric.createdAt());
    }
}
