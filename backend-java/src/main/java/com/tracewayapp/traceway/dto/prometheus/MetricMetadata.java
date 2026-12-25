package com.tracewayapp.traceway.dto.prometheus;

/** What is known about a metric. */
public record MetricMetadata(String type, String help, String unit) {}
