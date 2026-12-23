package com.tracewayapp.traceway.queries.promql.histogram;

import com.tracewayapp.traceway.queries.text.GoFloat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * A native histogram with float counts: exponential buckets on both sides of a zero bucket, or custom bounds.
 * Arithmetic changes the histogram it is called on, so callers {@link #copy()} what they do not own. Spans and custom
 * bounds are replaced as a whole and never written to, which lets copies share them.
 */
public final class FloatHistogram {
    private static final double[] NO_VALUES = {};

    ResetHint hint;
    int schema;
    double zeroThreshold;
    double zeroCount;
    double count;
    double sum;
    Span[] positiveSpans;
    double[] positiveBuckets;
    Span[] negativeSpans;
    double[] negativeBuckets;
    double[] customValues;

    public FloatHistogram(
        ResetHint hint, int schema, double zeroThreshold, double zeroCount, double count, double sum,
        Span[] positiveSpans, double[] positiveBuckets, Span[] negativeSpans, double[] negativeBuckets, double[] customValues
    ) {
        this.hint = hint;
        this.schema = schema;
        this.zeroThreshold = zeroThreshold;
        this.zeroCount = zeroCount;
        this.count = count;
        this.sum = sum;
        this.positiveSpans = positiveSpans == null ? Span.NONE : positiveSpans;
        this.positiveBuckets = positiveBuckets == null ? NO_VALUES : positiveBuckets;
        this.negativeSpans = negativeSpans == null ? Span.NONE : negativeSpans;
        this.negativeBuckets = negativeBuckets == null ? NO_VALUES : negativeBuckets;
        this.customValues = customValues == null ? NO_VALUES : customValues;
    }

    /** What adding or subtracting noticed, for the annotations of a query. */
    public record AddResult(FloatHistogram compensation, boolean resetCollision, boolean boundsReconciled) {}

    public FloatHistogram copy() {
        return new FloatHistogram(hint, schema, zeroThreshold, zeroCount, count, sum,
            positiveSpans, positiveBuckets.clone(), negativeSpans, negativeBuckets.clone(), customValues);
    }

    /** The same histogram under another hint, sharing its buckets. */
    public FloatHistogram withHint(ResetHint newHint) {
        if (hint == newHint) {
            return this;
        }
        return new FloatHistogram(newHint, schema, zeroThreshold, zeroCount, count, sum,
            positiveSpans, positiveBuckets, negativeSpans, negativeBuckets, customValues);
    }

    public ResetHint hint() {
        return hint;
    }

    public FloatHistogram setHint(ResetHint newHint) {
        hint = newHint;
        return this;
    }

    public int schema() {
        return schema;
    }

    public double zeroThreshold() {
        return zeroThreshold;
    }

    public double zeroCount() {
        return zeroCount;
    }

    public double count() {
        return count;
    }

    public double sum() {
        return sum;
    }

    public double[] customValues() {
        return customValues;
    }

    public boolean usesCustomBuckets() {
        return Bounds.isCustom(schema);
    }

    public boolean hasNegativeBuckets() {
        return negativeBuckets.length > 0;
    }

    public boolean hasPositiveBuckets() {
        return positiveBuckets.length > 0;
    }

    /** Bytes Prometheus counts for this histogram; the sample limits of a query are charged by it. */
    public int size() {
        return 168 + 8 * (positiveSpans.length + negativeSpans.length + positiveBuckets.length + negativeBuckets.length
            + customValues.length);
    }

    public void validate() {
        Validation.check(this);
    }

    public FloatHistogram multiply(double factor) {
        zeroCount *= factor;
        count *= factor;
        sum *= factor;
        for (int i = 0; i < positiveBuckets.length; i++) {
            positiveBuckets[i] *= factor;
        }
        for (int i = 0; i < negativeBuckets.length; i++) {
            negativeBuckets[i] *= factor;
        }
        if (factor < 0) {
            hint = ResetHint.GAUGE;
        }
        return this;
    }

    public FloatHistogram divide(double scalar) {
        zeroCount /= scalar;
        count /= scalar;
        sum /= scalar;
        if (scalar == 0) {
            // Every bucket would be NaN or infinite.
            positiveBuckets = NO_VALUES;
            negativeBuckets = NO_VALUES;
            positiveSpans = Span.NONE;
            negativeSpans = Span.NONE;
            return this;
        }
        for (int i = 0; i < positiveBuckets.length; i++) {
            positiveBuckets[i] /= scalar;
        }
        for (int i = 0; i < negativeBuckets.length; i++) {
            negativeBuckets[i] /= scalar;
        }
        if (scalar < 0) {
            hint = ResetHint.GAUGE;
        }
        return this;
    }

    public AddResult add(FloatHistogram other) {
        return combine(other, false);
    }

    public AddResult subtract(FloatHistogram other) {
        return combine(other, true);
    }

    private AddResult combine(FloatHistogram other, boolean negative) {
        checkCompatible(other);
        checkSpansForReduction(other);
        boolean collision = adjustHint(other);
        double sign = negative ? -1 : 1;
        if (!usesCustomBuckets()) {
            double otherZero = reconcileZeroBuckets(other, null).sum;
            zeroCount += sign * otherZero;
        }
        count += sign * other.count;
        sum += sign * other.sum;
        boolean reconciled = addSides(other, negative, null);
        return new AddResult(null, collision, reconciled);
    }

    /**
     * Adds with compensated summation. {@code compensation} is the one an earlier call returned, or null for the first
     * addition; adding it to this histogram at the end gives the sum.
     */
    public AddResult kahanAdd(FloatHistogram other, FloatHistogram compensation) {
        checkCompatible(other);
        boolean collision = adjustHint(other);
        FloatHistogram c = compensation != null ? compensation : emptyCompensation();
        if (!usesCustomBuckets()) {
            Kahan otherZero = reconcileZeroBuckets(other, c);
            Kahan zero = new Kahan(zeroCount, c.zeroCount).add(otherZero.sum).add(otherZero.compensation);
            zeroCount = zero.sum;
            c.zeroCount = zero.compensation;
        }
        Kahan counts = new Kahan(count, c.count).add(other.count);
        count = counts.sum;
        c.count = counts.compensation;
        Kahan sums = new Kahan(sum, c.sum).add(other.sum);
        sum = sums.sum;
        c.sum = sums.compensation;
        boolean reconciled = addSides(other, false, c);
        c.schema = schema;
        c.zeroThreshold = zeroThreshold;
        c.positiveSpans = positiveSpans;
        c.negativeSpans = negativeSpans;
        c.customValues = customValues;
        return new AddResult(c, collision, reconciled);
    }

    private FloatHistogram emptyCompensation() {
        return new FloatHistogram(hint, schema, zeroThreshold, 0, 0, 0,
            positiveSpans, new double[positiveBuckets.length], negativeSpans, new double[negativeBuckets.length], customValues);
    }

    /** Adds the buckets of both sides; true when custom bounds differed and only the shared ones were kept. */
    private boolean addSides(FloatHistogram other, boolean negative, FloatHistogram c) {
        double[] positiveComp = c == null ? null : c.positiveBuckets;
        if (usesCustomBuckets() && !Arrays.equals(customValues, other.customValues)) {
            double[] shared = sharedBounds(customValues, other.customValues);
            setPositive(BucketLayout.addMismatched(negative, positiveSpans, positiveBuckets, customValues, positiveComp,
                other.positiveSpans, other.positiveBuckets, other.customValues, shared), c);
            customValues = shared;
            return true;
        }
        Side otherPositive = new Side(other.positiveSpans, other.positiveBuckets, null);
        Side positive = new Side(positiveSpans, positiveBuckets, positiveComp);
        if (usesCustomBuckets()) {
            addSide(positive, otherPositive, negative, true, c);
            return false;
        }
        Side otherNegative = new Side(other.negativeSpans, other.negativeBuckets, null);
        Side negativeSide = new Side(negativeSpans, negativeBuckets, c == null ? null : c.negativeBuckets);
        if (other.schema < schema) {
            positive = positive.reduce(schema, other.schema);
            negativeSide = negativeSide.reduce(schema, other.schema);
            schema = other.schema;
        } else if (other.schema > schema) {
            otherPositive = otherPositive.reduceCompensated(other.schema, schema, c != null);
            otherNegative = otherNegative.reduceCompensated(other.schema, schema, c != null);
        }
        addSide(positive, otherPositive, negative, true, c);
        addSide(negativeSide, otherNegative, negative, false, c);
        return false;
    }

    private record Side(Span[] spans, double[] buckets, double[] compensation) {
        Side reduce(int fromSchema, int toSchema) {
            BucketLayout reduced = BucketLayout.reduce(spans, buckets, compensation, fromSchema, toSchema);
            return new Side(reduced.spans(), reduced.buckets(), reduced.compensation());
        }

        Side reduceCompensated(int fromSchema, int toSchema, boolean compensated) {
            return new Side(spans, buckets, compensated ? new double[buckets.length] : null).reduce(fromSchema, toSchema);
        }
    }

    private void addSide(Side side, Side other, boolean negative, boolean positiveSide, FloatHistogram c) {
        if (other.compensation() == null && sameLayout(side.spans(), other.spans())) {
            addInPlace(side, other.buckets(), negative);
            if (positiveSide) {
                positiveSpans = side.spans();
                positiveBuckets = side.buckets();
            } else {
                negativeSpans = side.spans();
                negativeBuckets = side.buckets();
            }
            if (c != null && positiveSide) {
                c.positiveBuckets = side.compensation();
            } else if (c != null) {
                c.negativeBuckets = side.compensation();
            }
            return;
        }
        BucketLayout layout = new BucketLayout(side.spans(), side.buckets(), side.compensation());
        layout.add(schema, zeroThreshold, negative, other.spans(), other.buckets(), other.compensation());
        if (positiveSide) {
            setPositive(layout, c);
        } else {
            setNegative(layout, c);
        }
    }

    /** Whether both sides hold the same buckets, all above the zero bucket, so that adding is one pass over the counts. */
    private boolean sameLayout(Span[] a, Span[] b) {
        if (a.length == 0 || a != b && !Arrays.equals(a, b)) {
            return false;
        }
        for (Span span : a) {
            if (span.length() == 0) {
                return false;
            }
        }
        return usesCustomBuckets() || Bounds.exponential(a[0].offset(), schema) > zeroThreshold;
    }

    private static void addInPlace(Side side, double[] other, boolean negative) {
        double[] counts = side.buckets();
        double[] comp = side.compensation();
        Kahan sum = new Kahan();
        for (int i = 0; i < counts.length; i++) {
            double value = negative ? -other[i] : other[i];
            if (comp == null) {
                counts[i] += value;
                continue;
            }
            sum.sum = counts[i];
            sum.compensation = comp[i];
            sum.add(value);
            counts[i] = sum.sum;
            comp[i] = sum.compensation;
        }
    }

    private void setPositive(BucketLayout layout, FloatHistogram c) {
        positiveSpans = layout.spans();
        positiveBuckets = layout.buckets();
        if (c != null) {
            c.positiveBuckets = layout.compensation();
        }
    }

    private void setNegative(BucketLayout layout, FloatHistogram c) {
        negativeSpans = layout.spans();
        negativeBuckets = layout.buckets();
        if (c != null) {
            c.negativeBuckets = layout.compensation();
        }
    }

    private static double[] sharedBounds(double[] a, double[] b) {
        double[] shared = new double[Math.min(a.length, b.length)];
        int n = 0;
        for (int i = 0, j = 0; i < a.length && j < b.length; ) {
            if (a[i] == b[j]) {
                shared[n++] = a[i++];
                j++;
            } else if (a[i] < b[j]) {
                i++;
            } else {
                j++;
            }
        }
        return Arrays.copyOf(shared, n);
    }

    private void checkCompatible(FloatHistogram other) {
        if (usesCustomBuckets() != other.usesCustomBuckets()) {
            throw HistogramException.incompatible();
        }
    }

    private void checkSpansForReduction(FloatHistogram other) {
        if (schema != other.schema) {
            FloatHistogram reduced = other.schema < schema ? this : other;
            Validation.checkSpans(reduced.positiveSpans, reduced.positiveBuckets.length);
            Validation.checkSpans(reduced.negativeSpans, reduced.negativeBuckets.length);
        }
    }

    /** The hint of a sum; true when one side says reset and the other says no reset. */
    private boolean adjustHint(FloatHistogram other) {
        if (hint == other.hint || hint == ResetHint.GAUGE) {
            return false;
        }
        if (other.hint == ResetHint.GAUGE) {
            hint = ResetHint.GAUGE;
            return false;
        }
        boolean collision = hint != ResetHint.UNKNOWN && other.hint != ResetHint.UNKNOWN;
        hint = ResetHint.UNKNOWN;
        return collision;
    }

    public FloatHistogram copyToSchema(int target) {
        FloatHistogram copy = copy();
        if (target != schema) {
            Side positive = new Side(positiveSpans, positiveBuckets, null).reduce(schema, target);
            Side negative = new Side(negativeSpans, negativeBuckets, null).reduce(schema, target);
            copy.schema = target;
            copy.positiveSpans = positive.spans();
            copy.positiveBuckets = positive.buckets();
            copy.negativeSpans = negative.spans();
            copy.negativeBuckets = negative.buckets();
        }
        return copy;
    }

    public FloatHistogram compact(int maxEmptyBuckets) {
        compact(maxEmptyBuckets, null);
        return this;
    }

    private void compact(int maxEmpty, FloatHistogram c) {
        BucketLayout positive = new BucketLayout(positiveSpans, positiveBuckets, c == null ? null : c.positiveBuckets);
        positive.compact(maxEmpty);
        setPositive(positive, c);
        BucketLayout negative = new BucketLayout(negativeSpans, negativeBuckets, c == null ? null : c.negativeBuckets);
        negative.compact(maxEmpty);
        setNegative(negative, c);
    }

    /**
     * Widens the narrower zero bucket until both match, moving the buckets it swallows into it. Returns the zero count
     * of the other histogram at the common width; the other histogram itself does not change.
     */
    private Kahan reconcileZeroBuckets(FloatHistogram other, FloatHistogram c) {
        Kahan otherZero = new Kahan(other.zeroCount, 0);
        double otherThreshold = other.zeroThreshold;
        while (otherThreshold != zeroThreshold) {
            if (zeroThreshold > otherThreshold) {
                WidenedZero widened = other.widenZeroBucket(zeroThreshold, null);
                otherZero = widened.count();
                otherThreshold = widened.threshold();
            }
            if (otherThreshold > zeroThreshold) {
                WidenedZero widened = widenZeroBucket(otherThreshold, c);
                zeroCount = widened.count().sum;
                zeroThreshold = widened.threshold();
                if (c != null) {
                    c.zeroCount = widened.count().compensation;
                }
                trimBucketsInZeroBucket(c);
            }
        }
        return otherZero;
    }

    private record WidenedZero(Kahan count, double threshold) {}

    /** The zero count at a bigger threshold, which grows further when it would cut a populated bucket in two. */
    private WidenedZero widenZeroBucket(double threshold, FloatHistogram c) {
        Kahan total = new Kahan(zeroCount, c == null ? 0 : c.zeroCount);
        if (threshold == zeroThreshold) {
            return new WidenedZero(total, threshold);
        }
        List<Bucket> positive = positive();
        List<Bucket> negative = negative();
        while (true) {
            total.sum = zeroCount;
            threshold = addBelow(total, positive, c == null ? null : c.positiveBuckets, threshold);
            double widened = addBelow(total, negative, c == null ? null : c.negativeBuckets, threshold);
            if (widened == threshold) {
                return new WidenedZero(total, threshold);
            }
            threshold = widened;
        }
    }

    private static double addBelow(Kahan total, List<Bucket> buckets, double[] comp, double threshold) {
        for (int i = 0; i < buckets.size(); i++) {
            Bucket b = buckets.get(i);
            double inner = b.upper() > 0 ? b.lower() : -b.upper();
            double outer = b.upper() > 0 ? b.upper() : -b.lower();
            if (inner >= threshold) {
                break;
            }
            total.add(b.count());
            if (comp != null) {
                total.add(comp[i]);
            }
            if (outer > threshold) {
                return b.count() != 0 ? outer : threshold;
            }
        }
        return threshold;
    }

    private void trimBucketsInZeroBucket(FloatHistogram c) {
        zeroBelow(positive(), positiveBuckets, c == null ? null : c.positiveBuckets);
        zeroBelow(negative(), negativeBuckets, c == null ? null : c.negativeBuckets);
        compact(0, c);
    }

    private void zeroBelow(List<Bucket> buckets, double[] counts, double[] comp) {
        for (int i = 0; i < buckets.size(); i++) {
            Bucket b = buckets.get(i);
            if ((b.upper() > 0 ? b.lower() : -b.upper()) >= zeroThreshold) {
                return;
            }
            counts[i] = 0;
            if (comp != null) {
                comp[i] = 0;
            }
        }
    }

    /** Whether a counter was reset between the previous histogram and this one. */
    public boolean detectReset(FloatHistogram previous) {
        if (hint == ResetHint.RESET) {
            return true;
        }
        if (hint == ResetHint.NOT_RESET) {
            return false;
        }
        if (count < previous.count) {
            return true;
        }
        if (usesCustomBuckets()) {
            if (!previous.usesCustomBuckets()) {
                return true;
            }
            if (!Arrays.equals(customValues, previous.customValues)) {
                return detectResetOnSharedBounds(previous);
            }
        }
        if (schema > previous.schema || zeroThreshold < previous.zeroThreshold) {
            return true;
        }
        if (previous.usesCustomBuckets() != usesCustomBuckets()) {
            throw new IllegalStateException("cannot merge from custom buckets schema to exponential schema");
        }
        WidenedZero previousZero = previous.widenZeroBucket(zeroThreshold, null);
        if (previousZero.threshold() != zeroThreshold || zeroCount < previousZero.count().sum) {
            return true;
        }
        return detectReset(previous, true) || detectReset(previous, false);
    }

    private boolean detectReset(FloatHistogram previous, boolean positiveSide) {
        SparseCounts now = SparseCounts.of(this, positiveSide, zeroThreshold, schema);
        SparseCounts before = SparseCounts.of(previous, positiveSide, zeroThreshold, schema);
        int at = 0;
        for (int i = 0; i < before.size; i++) {
            while (at < now.size && now.indexes[at] < before.indexes[i]) {
                at++;
            }
            boolean missing = at == now.size || now.indexes[at] > before.indexes[i];
            if (missing ? before.counts[i] != 0 : now.counts[at] < before.counts[i]) {
                return true;
            }
        }
        return false;
    }

    /** The buckets of one side at a lower resolution, without those inside a zero bucket of the given width. */
    private static final class SparseCounts {
        final int[] indexes;
        final double[] counts;
        int size;

        private SparseCounts(int capacity) {
            indexes = new int[capacity];
            counts = new double[capacity];
        }

        static SparseCounts of(FloatHistogram h, boolean positive, double start, int schema) {
            Span[] spans = positive ? h.positiveSpans : h.negativeSpans;
            double[] buckets = positive ? h.positiveBuckets : h.negativeBuckets;
            SparseCounts out = new SparseCounts(buckets.length);
            boolean custom = Bounds.isCustom(schema);
            int index = 0;
            int bucket = 0;
            for (Span span : spans) {
                index += span.offset();
                for (int j = 0; j < span.length() && bucket < buckets.length; j++, index++, bucket++) {
                    int target = custom ? index : Bounds.targetIndex(index, h.schema, schema);
                    if (out.size == 0 && start != 0 && !custom && Bounds.exponential(target, schema) <= start) {
                        continue;
                    }
                    if (out.size == 0 || out.indexes[out.size - 1] != target) {
                        out.indexes[out.size++] = target;
                    }
                    out.counts[out.size - 1] += buckets[bucket];
                }
            }
            return out;
        }
    }

    private boolean detectResetOnSharedBounds(FloatHistogram previous) {
        double[] shared = sharedBounds(customValues, previous.customValues);
        double[] now = rollUp(shared);
        double[] before = previous.rollUp(shared);
        for (int i = 0; i < now.length; i++) {
            if (now[i] < before[i]) {
                return true;
            }
        }
        return false;
    }

    private double[] rollUp(double[] bounds) {
        double[] sums = new double[bounds.length + 1];
        int at = 0;
        for (Bucket b : positive()) {
            while (at < bounds.length && b.upper() > bounds[at]) {
                at++;
            }
            sums[at] += b.count();
        }
        return sums;
    }

    /** The positive buckets, or the custom ones, from the smallest up; empty buckets inside a span are included. */
    public List<Bucket> positive() {
        return buckets(positiveSpans, positiveBuckets, true);
    }

    /** The negative buckets from the one closest to zero down. */
    public List<Bucket> negative() {
        return buckets(negativeSpans, negativeBuckets, false);
    }

    private List<Bucket> buckets(Span[] spans, double[] counts, boolean positive) {
        List<Bucket> out = new ArrayList<>(counts.length);
        boolean custom = usesCustomBuckets();
        int index = 0;
        for (Span span : spans) {
            index += span.offset();
            for (int j = 0; j < span.length() && out.size() < counts.length; j++, index++) {
                double far = Bounds.upper(index, schema, customValues);
                double near = Bounds.upper(index - 1, schema, customValues);
                double lower = positive ? near : -far;
                double upper = positive ? far : -near;
                boolean lowerInclusive = custom ? index == 0 : lower < 0;
                boolean upperInclusive = custom || upper > 0;
                out.add(new Bucket(lower, upper, lowerInclusive, upperInclusive, counts[out.size()], index));
            }
        }
        return out;
    }

    public Bucket zeroBucket() {
        return new Bucket(-zeroThreshold, zeroThreshold, true, true, zeroCount, 0);
    }

    /** All buckets in ascending order, with the ones next to the zero bucket cut where they overlap it. */
    public List<Bucket> all() {
        List<Bucket> positive = positive();
        List<Bucket> negative = usesCustomBuckets() ? List.of() : negative();
        List<Bucket> out = new ArrayList<>(positive.size() + negative.size() + 1);
        for (Bucket b : negative.reversed()) {
            out.add(cutAtZeroBucket(b));
        }
        if (zeroCount > 0) {
            out.add(zeroBucket());
        }
        for (Bucket b : positive) {
            out.add(cutAtZeroBucket(b));
        }
        return out;
    }

    public List<Bucket> allReversed() {
        List<Bucket> all = all();
        Collections.reverse(all);
        return all;
    }

    private Bucket cutAtZeroBucket(Bucket b) {
        if (b.upper() < 0 && b.upper() > -zeroThreshold) {
            return b.withBounds(b.lower(), -zeroThreshold);
        }
        if (b.lower() > 0 && b.lower() < zeroThreshold) {
            return b.withBounds(zeroThreshold, b.upper());
        }
        return b;
    }

    public boolean hasOverflow() {
        return Double.isInfinite(zeroCount) || Double.isInfinite(count) || Double.isInfinite(sum)
            || anyInfinite(positiveBuckets) || anyInfinite(negativeBuckets) || anyInfinite(customValues);
    }

    private static boolean anyInfinite(double[] values) {
        for (double v : values) {
            if (Double.isInfinite(v)) {
                return true;
            }
        }
        return false;
    }

    /** Keeps the observations at or below a value ({@code </}) or at or above it ({@code >/}). */
    public FloatHistogram trim(double at, boolean upper) {
        return new HistogramTrimmer(this, at, upper).trim();
    }

    /** Equal in everything but the reset hint, comparing floats bit by bit. */
    public boolean sameAs(FloatHistogram other) {
        return other != null && schema == other.schema
            && sameBits(count, other.count) && sameBits(sum, other.sum)
            && (!usesCustomBuckets() || Arrays.equals(customValues, other.customValues))
            && zeroThreshold == other.zeroThreshold && sameBits(zeroCount, other.zeroCount)
            && sameSpans(negativeSpans, other.negativeSpans) && sameBits(negativeBuckets, other.negativeBuckets)
            && sameSpans(positiveSpans, other.positiveSpans) && sameBits(positiveBuckets, other.positiveBuckets);
    }

    private static boolean sameBits(double a, double b) {
        return Double.doubleToRawLongBits(a) == Double.doubleToRawLongBits(b);
    }

    private static boolean sameBits(double[] a, double[] b) {
        if (a.length != b.length) {
            return false;
        }
        for (int i = 0; i < a.length; i++) {
            if (!sameBits(a[i], b[i])) {
                return false;
            }
        }
        return true;
    }

    /** Whether the spans cover the same buckets once empty spans are folded into the next one. */
    private static boolean sameSpans(Span[] a, Span[] b) {
        return a == b || withoutEmpty(a).equals(withoutEmpty(b));
    }

    private static List<Span> withoutEmpty(Span[] spans) {
        List<Span> out = new ArrayList<>(spans.length);
        int offset = 0;
        for (Span span : spans) {
            offset += span.offset();
            if (span.length() > 0) {
                out.add(new Span(offset, span.length()));
                offset = 0;
            }
        }
        return out;
    }

    public Span[] positiveSpans() {
        return positiveSpans;
    }

    public double[] positiveBuckets() {
        return positiveBuckets;
    }

    public Span[] negativeSpans() {
        return negativeSpans;
    }

    public double[] negativeBuckets() {
        return negativeBuckets;
    }

    /** {@code {count:10, sum:12.5, (1,2]:3, ...}}. */
    @Override
    public String toString() {
        StringBuilder out = new StringBuilder("{count:").append(GoFloat.g(count)).append(", sum:").append(GoFloat.g(sum));
        for (Bucket b : negative().reversed()) {
            append(out, b);
        }
        if (zeroCount != 0) {
            append(out, zeroBucket());
        }
        for (Bucket b : positive()) {
            append(out, b);
        }
        return out.append('}').toString();
    }

    private static void append(StringBuilder out, Bucket b) {
        if (b.count() != 0) {
            out.append(", ").append(b);
        }
    }
}
