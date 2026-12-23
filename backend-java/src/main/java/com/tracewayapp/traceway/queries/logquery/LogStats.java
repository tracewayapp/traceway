package com.tracewayapp.traceway.queries.logquery;

import java.time.Duration;

/** What a query read. */
public record LogStats(long lines, long bytes, Duration duration) {}
