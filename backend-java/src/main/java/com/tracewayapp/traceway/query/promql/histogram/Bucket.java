package com.tracewayapp.traceway.query.promql.histogram;

import com.tracewayapp.traceway.util.FloatText;
import com.tracewayapp.traceway.util.PortableMath;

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
        double logLower = PortableMath.log2(Math.abs(lower));
        double logUpper = PortableMath.log2(Math.abs(upper));
        double logV = PortableMath.log2(Math.abs(v));
        if (v > 0) {
            return (logV - logLower) / (logUpper - logLower);
        }
        return 1 - (logV - logUpper) / (logLower - logUpper);
    }

    @Override
    public String toString() {
        return (lowerInclusive ? "[" : "(") + FloatText.g(lower) + "," + FloatText.g(upper) + (upperInclusive ? "]" : ")")
            + ":" + FloatText.g(count);
    }
}
