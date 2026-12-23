package com.tracewayapp.traceway.queries.logquery;

/** A parsed LogQL metric query. */
public interface MetricQuery {
    /** Whether a range aggregation reads log lines after its evaluation time. */
    boolean looksAhead();
}
