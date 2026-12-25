package com.tracewayapp.traceway.models.telemetry;

import java.util.List;

/** The values of a profile over time for one value of a dimension. */
public record ProfileSeries(String key, List<TimePoint> points) {}
