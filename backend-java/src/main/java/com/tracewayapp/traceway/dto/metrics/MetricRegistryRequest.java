package com.tracewayapp.traceway.dto.metrics;

import jakarta.validation.constraints.NotEmpty;

/** What is known about a metric. An empty type or unit keeps the one it has; the description is replaced. */
public record MetricRegistryRequest(@NotEmpty String name, String metricType, String unit, String description) {}
