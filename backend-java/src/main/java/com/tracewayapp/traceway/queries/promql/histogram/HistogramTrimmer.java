package com.tracewayapp.traceway.queries.promql.histogram;

import java.util.List;

/** Cuts a histogram at a value and estimates count and sum of what is left. */
final class HistogramTrimmer {
    private final FloatHistogram h;
    private final double at;
    private final boolean upper;
    private double count;
    private double sum;
    private boolean trimmed;

    /** How much of a bucket is kept and where its observations are assumed to be. */
    private record Kept(double count, double midpoint) {
        static final Kept NOTHING = new Kept(0, 0);
    }

    HistogramTrimmer(FloatHistogram h, double at, boolean upper) {
        this.h = h;
        this.at = at;
        this.upper = upper;
    }

    FloatHistogram trim() {
        boolean hasPositive = trimSide(h.positive(), h.positiveBuckets, true);
        boolean hasNegative = trimSide(h.negative(), h.negativeBuckets, false);
        if (h.zeroCount > 0) {
            Kept kept = trimZeroBucket(hasNegative, hasPositive);
            trimmed |= h.zeroCount != kept.count;
            h.zeroCount = kept.count;
            add(kept);
        }
        if (trimmed) {
            h.count = count;
            h.sum = sum;
            h.compact(0);
        }
        return h;
    }

    private void add(Kept kept) {
        count += kept.count;
        sum += kept.midpoint * kept.count;
    }

    private boolean trimSide(List<Bucket> buckets, double[] counts, boolean positive) {
        boolean populated = false;
        for (int i = 0; i < counts.length; i++) {
            Bucket b = buckets.get(i);
            if (b.count() == 0) {
                continue;
            }
            populated = true;
            Kept kept = trim(b, positive);
            add(kept);
            if (counts[i] != kept.count) {
                counts[i] = kept.count;
                trimmed = true;
            }
        }
        return populated;
    }

    private Kept trim(Bucket b, boolean positive) {
        if (upper ? b.upper() <= at : b.lower() >= at) {
            return new Kept(b.count(), midpoint(b.lower(), b.upper(), positive));
        }
        if (!(upper ? b.lower() < at : b.upper() > at)) {
            return Kept.NOTHING;
        }
        if (b.lower() == Double.NEGATIVE_INFINITY) {
            return trimOpenBelow(b);
        }
        if (b.upper() == Double.POSITIVE_INFINITY) {
            return trimOpenAbove(b);
        }
        double below = at <= b.lower() ? 0 : at >= b.upper() ? b.count() : b.count() * b.fractionBelow(at, h.usesCustomBuckets());
        return upper
            ? new Kept(below, midpoint(b.lower(), at, positive))
            : new Kept(b.count() - below, midpoint(at, b.upper(), positive));
    }

    private Kept trimOpenBelow(Bucket b) {
        boolean finiteAbove = b.upper() != Double.POSITIVE_INFINITY;
        if (upper) {
            if (at >= b.upper()) {
                return new Kept(b.count(), 0);
            }
            if (at > 0 && b.upper() > 0 && finiteAbove) {
                return new Kept(b.count() * at / b.upper(), at / 2);
            }
            if (b.upper() <= 0) {
                return new Kept(b.count(), at);
            }
            return Kept.NOTHING;
        }
        if (at <= b.lower()) {
            return new Kept(b.count(), 0);
        }
        if (at >= 0 && b.upper() > at && finiteAbove) {
            return new Kept(b.count() * (1 - at / b.upper()), (at + b.upper()) / 2);
        }
        return new Kept(0, finiteAbove ? b.upper() : 0);
    }

    private Kept trimOpenAbove(Bucket b) {
        return !upper && at >= b.lower() ? new Kept(b.count(), at) : new Kept(0, b.lower());
    }

    private Kept trimZeroBucket(boolean hasNegative, boolean hasPositive) {
        double low = hasPositive && !hasNegative ? 0 : -h.zeroThreshold;
        double high = hasNegative && !hasPositive ? 0 : h.zeroThreshold;
        double middle = (low + high) / 2;
        if (upper) {
            if (at <= low) {
                return Kept.NOTHING;
            }
            return at >= high ? new Kept(h.zeroCount, middle)
                : new Kept(h.zeroCount * ((at - low) / (high - low)), (low + at) / 2);
        }
        if (at <= low) {
            return new Kept(h.zeroCount, middle);
        }
        return at >= high ? Kept.NOTHING : new Kept(h.zeroCount * ((high - at) / (high - low)), (at + high) / 2);
    }

    private double midpoint(double low, double high, boolean positive) {
        if (Double.isInfinite(low)) {
            if (Double.isInfinite(high)) {
                return 0;
            }
            return high > 0 ? high / 2 : high;
        }
        if (Double.isInfinite(high)) {
            return low;
        }
        if (h.usesCustomBuckets()) {
            return (low + high) / 2;
        }
        double mean = Math.sqrt(Math.abs(low * high));
        return positive ? mean : -mean;
    }
}
