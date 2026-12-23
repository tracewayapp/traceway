package com.tracewayapp.traceway.queries.promql.histogram;

/** An operation on histograms that cannot be combined, or a histogram whose buckets do not add up. */
public final class HistogramException extends RuntimeException {
    static final String INCOMPATIBLE =
        "cannot apply this operation on histograms with a mix of exponential and custom bucket schemas";

    private final boolean incompatibleSchema;

    HistogramException(String message) {
        this(message, false);
    }

    private HistogramException(String message, boolean incompatibleSchema) {
        super(message, null, false, false);
        this.incompatibleSchema = incompatibleSchema;
    }

    static HistogramException incompatible() {
        return new HistogramException(INCOMPATIBLE, true);
    }

    /** Whether exponential and custom buckets were mixed, which a query reports as a warning instead of failing. */
    public boolean incompatibleSchema() {
        return incompatibleSchema;
    }
}
