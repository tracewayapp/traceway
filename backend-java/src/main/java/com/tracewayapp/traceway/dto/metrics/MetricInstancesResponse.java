package com.tracewayapp.traceway.dto.metrics;

import java.util.List;

/** The servers that sent metrics. */
public record MetricInstancesResponse(List<String> instances) {}
