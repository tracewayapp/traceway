package com.tracewayapp.traceway.models.telemetry;

import java.time.Instant;

public record TrendPoint(Instant timestamp, long count) {}
