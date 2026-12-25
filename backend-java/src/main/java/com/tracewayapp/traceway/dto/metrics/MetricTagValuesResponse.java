package com.tracewayapp.traceway.dto.metrics;

import java.util.List;

/** The values of one tag of a metric, sorted. */
public record MetricTagValuesResponse(List<String> values) {}
