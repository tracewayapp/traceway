package com.tracewayapp.traceway.queries.promquery;

import java.util.Map;

/** A stored series of a point metric, its samples in time order. Times are Unix milliseconds. */
public record PointSeries(String name, Map<String, String> tags, long[] times, double[] values) {}
