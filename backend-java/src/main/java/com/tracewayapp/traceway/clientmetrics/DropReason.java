package com.tracewayapp.traceway.clientmetrics;

/** Why an observation was dropped: the keys of the health block and the {@code reason} tag of the drop counter. */
public enum DropReason {
    UNKNOWN_METRIC("unknown_metric"),
    CARDINALITY("cardinality"),
    LATE("late"),
    RATE_LIMIT("rate_limit"),
    REQUEST_LIMIT("request_limit"),
    MEMORY("memory"),
    UNSUPPORTED("unsupported"),
    TEMPORALITY("temporality"),
    FLUSH_FAILED("flush_failed"),
    /** A resend of a payload that had arrived the first time. */
    DUPLICATE("duplicate");

    private final String key;

    DropReason(String key) {
        this.key = key;
    }

    public String key() {
        return key;
    }
}
