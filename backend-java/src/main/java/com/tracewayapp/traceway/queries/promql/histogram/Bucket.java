package com.tracewayapp.traceway.queries.promql.histogram;

import com.tracewayapp.traceway.queries.text.GoFloat;
import com.tracewayapp.traceway.queries.text.GoMath;

/** One bucket of a histogram with its bounds. */
public record Bucket(double lower, double upper, boolean lowerInclusive, boolean upperInclusive, double count, int index) {
    Bucket withBounds(double newLower, double newUpper) {
        return new Bucket(newLower, newUpper, lowerInclusive, upperInclusive, count, index);
    }

    /** The share of the bucket below v, interpolated linearly or on the exponential scale. */
    public double fractionBelow(double v, boolean linear) {
        if (linear) {
            return (v - lower) / (upper - lower);
        }
        double logLower = GoMath.log2(Math.abs(lower));
        double logUpper = GoMath.log2(Math.abs(upper));
        double logV = GoMath.log2(Math.abs(v));
        if (v > 0) {
            return (logV - logLower) / (logUpper - logLower);
        }
        return 1 - (logV - logUpper) / (logLower - logUpper);
    }

    @Override
    public String toString() {
        return (lowerInclusive ? "[" : "(") + GoFloat.g(lower) + "," + GoFloat.g(upper) + (upperInclusive ? "]" : ")")
            + ":" + GoFloat.g(count);
    }
}
