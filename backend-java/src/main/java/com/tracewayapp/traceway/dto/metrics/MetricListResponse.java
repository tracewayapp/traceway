package com.tracewayapp.traceway.dto.metrics;

import com.tracewayapp.traceway.models.telemetry.DiscoveredMetric;
import java.util.List;

/** The metrics a project sent in a range, by name. */
public record MetricListResponse(List<DiscoveredMetric> metrics) {}
