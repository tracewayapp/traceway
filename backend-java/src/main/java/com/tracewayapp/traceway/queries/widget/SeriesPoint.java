package com.tracewayapp.traceway.queries.widget;

import java.time.Instant;

/** One point of a chart. */
public record SeriesPoint(Instant timestamp, double value) {}
