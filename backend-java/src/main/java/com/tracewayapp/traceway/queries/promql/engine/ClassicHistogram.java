package com.tracewayapp.traceway.queries.promql.engine;

import com.tracewayapp.traceway.queries.promql.labels.Labels;
import java.util.ArrayList;
import java.util.List;

/** The {@code le} series of one classic histogram at one time. */
final class ClassicHistogram {
    private static final double TOLERANCE = 1e-12;
    private static final double MIN_NORMAL = 0x1p-1022;

    /** Counts are cumulative. */
    private record Bucket(double upperBound, double count) {
        Bucket withCount(double newCount) {
            return new Bucket(upperBound, newCount);
        }
    }

    final Labels metric;
    private List<Bucket> buckets = new ArrayList<>();
    private boolean merged;
    /** Whether counts had to be raised because they fell from one bucket to the next, and between which bounds. */
    boolean forcedMonotonic;
    double minForced;
    double maxForced;
    double maxDifference;

    ClassicHistogram(Labels metric) {
        this.metric = metric;
    }

    void add(double upperBound, double count) {
        buckets.add(new Bucket(upperBound, count));
    }

    /** Sorts the buckets and joins those with the same bound; false when there is none for all observations. */
    private boolean prepare() {
        if (!merged) {
            merged = true;
            buckets.sort((a, b) -> a.upperBound < b.upperBound ? -1 : a.upperBound > b.upperBound ? 1 : 0);
            List<Bucket> joined = new ArrayList<>(buckets.size());
            for (Bucket bucket : buckets) {
                if (!joined.isEmpty() && joined.getLast().upperBound == bucket.upperBound) {
                    joined.set(joined.size() - 1, joined.getLast().withCount(joined.getLast().count + bucket.count));
                } else {
                    joined.add(bucket);
                }
            }
            buckets = joined;
        }
        return buckets.getLast().upperBound == Double.POSITIVE_INFINITY;
    }

    /** Scraped buckets are not from one moment and rounding makes them differ, but cumulative counts cannot fall. */
    private void forceMonotonic() {
        forcedMonotonic = false;
        minForced = Double.POSITIVE_INFINITY;
        maxForced = Double.NEGATIVE_INFINITY;
        maxDifference = 0;
        double previous = buckets.getFirst().count;
        for (int i = 1; i < buckets.size(); i++) {
            Bucket bucket = buckets.get(i);
            if (bucket.count == previous) {
                continue;
            }
            if (nearlyEqual(previous, bucket.count)) {
                buckets.set(i, bucket.withCount(previous));
            } else if (bucket.count < previous) {
                buckets.set(i, bucket.withCount(previous));
                forcedMonotonic = true;
                minForced = Math.min(minForced, bucket.upperBound);
                maxForced = Math.max(maxForced, bucket.upperBound);
                maxDifference = Math.max(maxDifference, previous - bucket.count);
            } else {
                previous = bucket.count;
            }
        }
    }

    private static boolean nearlyEqual(double a, double b) {
        if (Double.isNaN(a) && Double.isNaN(b) || a == b) {
            return true;
        }
        double sum = Math.abs(a) + Math.abs(b);
        double difference = Math.abs(a - b);
        if (a == 0 || b == 0 || sum < MIN_NORMAL) {
            return difference < TOLERANCE * MIN_NORMAL;
        }
        return difference / Math.min(sum, Double.MAX_VALUE) < TOLERANCE;
    }

    double quantile(double q) {
        forcedMonotonic = false;
        if (Double.isNaN(q)) {
            return Double.NaN;
        }
        if (q < 0) {
            return Double.NEGATIVE_INFINITY;
        }
        if (q > 1) {
            return Double.POSITIVE_INFINITY;
        }
        if (!prepare()) {
            return Double.NaN;
        }
        forceMonotonic();
        int last = buckets.size() - 1;
        double observations = buckets.get(last).count;
        if (last == 0 || observations == 0) {
            return Double.NaN;
        }
        double rank = q * observations;
        int low = 0;
        int high = last;
        while (low < high) {
            int middle = (low + high) >>> 1;
            if (buckets.get(middle).count >= rank) {
                high = middle;
            } else {
                low = middle + 1;
            }
        }
        if (low == last) {
            return buckets.get(last - 1).upperBound;
        }
        Bucket bucket = buckets.get(low);
        if (low == 0) {
            return bucket.upperBound <= 0 ? bucket.upperBound : bucket.upperBound * (rank / bucket.count);
        }
        Bucket below = buckets.get(low - 1);
        return below.upperBound
            + (bucket.upperBound - below.upperBound) * ((rank - below.count) / (bucket.count - below.count));
    }

    /** The share of observations between two values. */
    double fraction(double lower, double upper) {
        if (!prepare()) {
            return Double.NaN;
        }
        double count = buckets.getLast().count;
        if (count == 0 || Double.isNaN(lower) || Double.isNaN(upper)) {
            return Double.NaN;
        }
        return lower >= upper ? 0 : (countBelow(upper, count) - countBelow(lower, count)) / count;
    }

    private double countBelow(double value, double total) {
        double lowerBound = buckets.getFirst().upperBound <= 0 ? Double.NEGATIVE_INFINITY : 0;
        double below = 0;
        for (Bucket bucket : buckets) {
            if (lowerBound >= value) {
                return cap(below, total);
            }
            if (bucket.upperBound > value) {
                return cap(lowerBound == Double.NEGATIVE_INFINITY ? bucket.count
                    : below + (bucket.count - below) * (value - lowerBound) / (bucket.upperBound - lowerBound), total);
            }
            below = bucket.count;
            lowerBound = bucket.upperBound;
        }
        return total;
    }

    private static double cap(double count, double total) {
        return count > total ? total : count;
    }
}
