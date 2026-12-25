package com.tracewayapp.traceway.query.promql.histogram;

/** What is known about a counter reset between a histogram sample and the one before it. */
public enum ResetHint {
    UNKNOWN, RESET, NOT_RESET, GAUGE
}
