package com.tracewayapp.traceway.models.telemetry;

import java.time.Instant;

/** One value of a time series. */
public record TimePoint(Instant timestamp, double value) {}
