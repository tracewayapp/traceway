package com.tracewayapp.traceway.queries.logquery;

import com.tracewayapp.traceway.queries.promquery.PromResult;

/** The numbers of a metric query and what it read for them. */
public record LogMetrics(PromResult result, LogStats stats) {}
