package com.tracewayapp.traceway.query.promql;

/** The NaN bit patterns Prometheus tells apart. */
public final class SpecialValues {
    private static final long STALE_BITS = 0x7ff0000000000002L;

    /** Ends a series: a selector finds nothing until the next sample. */
    public static final double STALE = Double.longBitsToDouble(STALE_BITS);

    private SpecialValues() {}

    public static boolean isStale(double value) {
        return Double.doubleToRawLongBits(value) == STALE_BITS;
    }
}
