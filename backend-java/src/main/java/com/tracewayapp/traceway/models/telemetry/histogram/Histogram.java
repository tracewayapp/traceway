package com.tracewayapp.traceway.models.telemetry.histogram;

import com.tracewayapp.traceway.json.Json;
import com.tracewayapp.traceway.util.PortableMath;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import tools.jackson.core.type.TypeReference;

/**
 * A mergeable base-2 exponential histogram, the stored unit of every distribution metric. Bucket i holds the values in
 * (2^(i/8), 2^((i+1)/8)], about 9% wide, so a percentile is within about 4.5% of the true value. One scale everywhere is
 * what lets histograms of different clients, minutes and instances add up bucket by bucket.
 *
 * <p>Counts are doubles because a sampled client's observations weigh 1/rate. Not thread safe.
 */
public final class Histogram {
    public static final int SCALE = 3;
    /** Values at or under it are counted in the zero bucket. */
    public static final double ZERO_THRESHOLD = 1e-6;

    private static final int BUCKETS_PER_DOUBLING = 1 << SCALE;
    private static final double MAX_VALUE = 1e12;
    private static final double INVERSE_LN2 = 1 / 0.693147180559945309417232121458176568;

    private double count;
    private double weightSquares;
    private double sum;
    private double min;
    private double max;
    private double zero;
    private final TreeMap<Integer, Double> buckets = new TreeMap<>();

    /** One OTLP exponential histogram point; {@code sum}, {@code min} and {@code max} are null when not sent. */
    public record ExponentialPoint(int scale, Double sum, Double min, Double max, long zeroCount, int offset, List<Long> counts) {}

    /** One OTLP explicit-bounds histogram point; {@code sum}, {@code min} and {@code max} are null when not sent. */
    public record ExplicitPoint(List<Double> bounds, List<Long> counts, Double sum, Double min, Double max) {}

    /** Restores a stored row. */
    public static Histogram restore(double count, double sum, double min, double max, double zero, String buckets, double weightSquares) {
        Histogram h = new Histogram();
        h.count = count;
        h.sum = sum;
        h.min = min;
        h.max = max;
        h.zero = zero;
        h.weightSquares = weightSquares;
        if (buckets != null && !buckets.isEmpty()) {
            Map<Integer, Double> stored = Json.decode(buckets.getBytes(StandardCharsets.UTF_8), new TypeReference<Map<Integer, Double>>() {});
            if (stored != null) {
                h.buckets.putAll(stored);
            }
        }
        return h;
    }

    /** Restores a stored row whose buckets are two arrays, as ClickHouse keeps them. */
    public static Histogram restore(double count, double sum, double min, double max, double zero, List<Integer> indexes,
                                    double[] counts, double weightSquares) {
        Histogram h = new Histogram();
        h.count = count;
        h.sum = sum;
        h.min = min;
        h.max = max;
        h.zero = zero;
        h.weightSquares = weightSquares;
        for (int i = 0; i < Math.min(indexes.size(), counts.length); i++) {
            h.buckets.put(indexes.get(i), counts[i]);
        }
        return h;
    }

    /**
     * A finer source is merged down exactly (bucket i at scale s lies inside bucket i>>(s-3)); a coarser one goes to the
     * stored bucket in the middle of each source bucket, which is as precise as the source allows.
     */
    public static Histogram of(ExponentialPoint point, double weight) {
        Histogram h = new Histogram();
        if (!(weight > 0)) {
            return h;
        }
        double total = 0;
        int shift = point.scale() - SCALE;
        for (int i = 0; i < point.counts().size(); i++) {
            double n = unsigned(point.counts().get(i));
            if (n == 0) {
                continue;
            }
            int index = point.offset() + i;
            int stored;
            if (shift >= 0) {
                stored = index >> Math.min(shift, 31);
            } else if (-shift <= 20) {
                stored = (index << -shift) + ((1 << -shift) - 1) / 2;
            } else {
                continue;
            }
            h.addToBucket(stored, n * weight);
            total += n;
        }
        double zeroCount = unsigned(point.zeroCount());
        h.zero = zeroCount * weight;
        h.count = (total + zeroCount) * weight;
        h.weightSquares = h.count * weight;
        return h.finish(point.sum(), point.min(), point.max(), weight);
    }

    /**
     * The count of a bucket goes to the stored bucket at its geometric middle, and those of the two open-ended buckets to
     * their one known bound.
     */
    public static Histogram of(ExplicitPoint point, double weight) {
        Histogram h = new Histogram();
        if (!(weight > 0)) {
            return h;
        }
        for (int i = 0; i < point.counts().size(); i++) {
            double n = unsigned(point.counts().get(i)) * weight;
            if (n == 0) {
                continue;
            }
            double value = representative(point, i);
            h.weightSquares += n * weight;
            h.count += n;
            if (value < ZERO_THRESHOLD) {
                h.zero += n;
            } else {
                h.addToBucket(bucketIndex(Math.min(value, MAX_VALUE)), n);
            }
        }
        return h.finish(point.sum(), point.min(), point.max(), weight);
    }

    private static double representative(ExplicitPoint point, int bucket) {
        List<Double> bounds = point.bounds();
        boolean hasRange = point.min() != null && point.max() != null;
        if (bounds.isEmpty()) {
            return 0;
        }
        if (bucket == 0) {
            double high = bounds.getFirst();
            return hasRange && point.min() > 0 && point.min() < high ? Math.sqrt(point.min() * high) : high;
        }
        if (bucket >= bounds.size()) {
            double low = bounds.getLast();
            return hasRange && point.max() > low ? Math.sqrt(low * point.max()) : low;
        }
        double low = bounds.get(bucket - 1);
        double high = bounds.get(bucket);
        return low > 0 ? Math.sqrt(low * high) : high / 2;
    }

    private Histogram finish(Double sentSum, Double sentMin, Double sentMax, double weight) {
        if (!(count > 0)) {
            return new Histogram();
        }
        if (isNumber(sentMin) && isNumber(sentMax) && sentMin <= sentMax) {
            min = sentMin;
            max = sentMax;
        } else if (!buckets.isEmpty()) {
            min = zero > 0 ? 0 : lowerBound(buckets.firstKey());
            max = lowerBound(buckets.lastKey() + 1);
        }
        // A sum that is no number would spoil the sum and the average of every distribution merged with this one.
        if (isNumber(sentSum)) {
            sum = sentSum * weight;
        } else {
            buckets.forEach((index, n) -> sum += Math.sqrt(lowerBound(index) * lowerBound(index + 1)) * n);
        }
        return this;
    }

    private static boolean isNumber(Double sent) {
        return sent != null && Double.isFinite(sent);
    }

    private static double unsigned(long value) {
        return value >= 0 ? value : ((value >>> 1) | (value & 1)) * 2.0;
    }

    /** Exact for powers of two, which would otherwise land one bucket off when the logarithm rounds up. */
    public static int bucketIndex(double value) {
        int exponent = Math.getExponent(value) + 1;
        double fraction = Math.scalb(value, -exponent);
        double log2 = fraction == 0.5 ? exponent - 1 : PortableMath.log(fraction) * INVERSE_LN2 + exponent;
        return (int) Math.ceil(log2 * BUCKETS_PER_DOUBLING) - 1;
    }

    /** The lower bound of a bucket, which is the upper bound of the one before it. */
    public static double lowerBound(int index) {
        return PortableMath.pow(2, (double) index / BUCKETS_PER_DOUBLING);
    }

    private void addToBucket(int index, double n) {
        buckets.merge(index, n, Double::sum);
    }

    private void noteRange(double low, double high) {
        if (count == 0 || low < min) {
            min = low;
        }
        if (count == 0 || high > max) {
            max = high;
        }
    }

    /** Adds one value; false for one a histogram cannot hold. */
    public boolean observe(double value, double weight) {
        if (Double.isNaN(value) || Double.isInfinite(value) || value < 0 || !(weight > 0)) {
            return false;
        }
        double kept = Math.min(value, MAX_VALUE);
        noteRange(kept, kept);
        weightSquares = weightSquareSum() + weight * weight;
        count += weight;
        sum += kept * weight;
        if (kept < ZERO_THRESHOLD) {
            zero += weight;
        } else {
            addToBucket(bucketIndex(kept), weight);
        }
        return true;
    }

    public void merge(Histogram other) {
        if (other == null || !(other.count > 0)) {
            return;
        }
        noteRange(other.min, other.max);
        weightSquares = weightSquareSum() + other.weightSquareSum();
        count += other.count;
        sum += other.sum;
        zero += other.zero;
        other.buckets.forEach(this::addToBucket);
    }

    /**
     * What was added since {@code previous}, for a cumulative series; null when a count went down, which means the series
     * was reset and starts over.
     */
    public Histogram since(Histogram previous) {
        if (count < previous.count || zero < previous.zero) {
            return null;
        }
        Histogram delta = new Histogram();
        delta.weightSquares = Math.max(0, weightSquareSum() - previous.weightSquareSum());
        delta.count = count - previous.count;
        delta.sum = sum - previous.sum;
        delta.zero = zero - previous.zero;
        delta.min = min;
        delta.max = max;
        for (Map.Entry<Integer, Double> bucket : buckets.entrySet()) {
            double difference = bucket.getValue() - previous.buckets.getOrDefault(bucket.getKey(), 0.0);
            if (difference < 0) {
                return null;
            }
            if (difference > 0) {
                delta.buckets.put(bucket.getKey(), difference);
            }
        }
        return delta;
    }

    /** Every count multiplied by a factor. Quantiles do not change. */
    public Histogram scaled(double factor) {
        Histogram out = new Histogram();
        out.weightSquares = weightSquareSum() * factor * factor;
        out.count = count * factor;
        out.sum = sum * factor;
        out.min = min;
        out.max = max;
        out.zero = zero * factor;
        buckets.forEach((index, n) -> out.buckets.put(index, n * factor));
        return out;
    }

    /** Moves everything above the limit into the limit's bucket. */
    public void clamp(double limit) {
        if (max <= limit) {
            return;
        }
        int top = bucketIndex(limit);
        Map<Integer, Double> above = buckets.tailMap(top, false);
        double moved = above.values().stream().mapToDouble(Double::doubleValue).sum();
        above.clear();
        if (moved > 0) {
            addToBucket(top, moved);
        }
        max = limit;
        min = Math.min(min, limit);
        if (sum / count > limit) {
            sum = limit * count;
        }
    }

    /** The q-quantile (0..1), interpolated on a log scale inside the bucket and never outside the recorded range. */
    public double quantile(double q) {
        if (!(count > 0)) {
            return 0;
        }
        double rank = q * count;
        if (rank <= zero) {
            return Math.max(0, Math.min(min, max));
        }
        double seen = zero;
        double value = max;
        for (Map.Entry<Integer, Double> bucket : buckets.entrySet()) {
            double n = bucket.getValue();
            if (seen + n >= rank) {
                double low = lowerBound(bucket.getKey());
                value = low * PortableMath.pow(lowerBound(bucket.getKey() + 1) / low, (rank - seen) / n);
                break;
            }
            seen += n;
        }
        return Math.min(Math.max(value, min), max);
    }

    /** The observations at or under the threshold; a bucket it cuts through is split on a log scale. */
    public double countAtOrBelow(double threshold) {
        if (!(count > 0) || threshold < 0 || threshold < min) {
            return 0;
        }
        if (threshold >= max) {
            return count;
        }
        double good = zero;
        for (Map.Entry<Integer, Double> bucket : buckets.entrySet()) {
            double low = lowerBound(bucket.getKey());
            double high = lowerBound(bucket.getKey() + 1);
            if (threshold >= high) {
                good += bucket.getValue();
            } else if (threshold > low) {
                good += bucket.getValue() * PortableMath.log(threshold / low) / PortableMath.log(high / low);
            }
        }
        return Math.min(good, count);
    }

    /** Falls back to unit weights for histograms whose weights were not recorded. */
    public double weightSquareSum() {
        return weightSquares > 0 ? weightSquares : count;
    }

    /** The independent sample size after weighting, so scaled-up traffic does not count as evidence. */
    public double effectiveCount() {
        return count > 0 ? count * count / weightSquareSum() : 0;
    }

    public double count() {
        return count;
    }

    public double sum() {
        return sum;
    }

    public double min() {
        return min;
    }

    public double max() {
        return max;
    }

    public double zero() {
        return zero;
    }

    /** Counts by bucket index, ascending. */
    public Map<Integer, Double> buckets() {
        return Collections.unmodifiableMap(buckets);
    }

    /** The buckets as the JSON object the embedded backends store. */
    public String encodeBuckets() {
        Map<String, Double> out = new TreeMap<>();
        buckets.forEach((index, n) -> out.put(index.toString(), n));
        return Json.encodeString(out);
    }
}
