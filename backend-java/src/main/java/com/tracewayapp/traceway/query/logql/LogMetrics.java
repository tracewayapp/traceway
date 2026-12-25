package com.tracewayapp.traceway.query.logql;

import com.tracewayapp.traceway.query.promquery.PromResult;

/** The numbers of a metric query and what it read for them. */
public record LogMetrics(PromResult result, LogStats stats) {}
