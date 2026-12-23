package com.tracewayapp.traceway.queries.promquery;

import java.util.List;

/** A distribution metric and the tag keys its rows carry, sorted. */
public record HistogramMetric(String name, List<String> tagKeys) {}
