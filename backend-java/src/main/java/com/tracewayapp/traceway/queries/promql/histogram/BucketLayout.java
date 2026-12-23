package com.tracewayapp.traceway.queries.promql.histogram;

import java.util.Arrays;

/**
 * The editable buckets of one side of a histogram: spans, counts and, while a sum is running, the compensation of each
 * count. The span layout an operation leaves behind is visible to a query (equality compares it), so the operations
 * insert, merge and drop buckets in the order Prometheus does.
 */
final class BucketLayout {
    private int[] offsets;
    private int[] lengths;
    private int spanCount;
    private double[] counts;
    private double[] compensation;
    private int size;

    BucketLayout(Span[] spans, double[] buckets, double[] compensation) {
        this(spans.length, buckets.length, compensation != null);
        for (Span span : spans) {
            appendSpan(span.offset(), span.length());
        }
        System.arraycopy(buckets, 0, counts, 0, buckets.length);
        if (compensation != null) {
            System.arraycopy(compensation, 0, this.compensation, 0, buckets.length);
        }
        size = buckets.length;
    }

    private BucketLayout(int spans, int buckets, boolean compensated) {
        offsets = new int[spans + 2];
        lengths = new int[spans + 2];
        counts = new double[buckets + 4];
        compensation = compensated ? new double[buckets + 4] : null;
    }

    Span[] spans() {
        if (spanCount == 0) {
            return Span.NONE;
        }
        Span[] spans = new Span[spanCount];
        for (int i = 0; i < spanCount; i++) {
            spans[i] = new Span(offsets[i], lengths[i]);
        }
        return spans;
    }

    double[] buckets() {
        return Arrays.copyOf(counts, size);
    }

    double[] compensation() {
        return compensation == null ? null : Arrays.copyOf(compensation, size);
    }

    private void appendSpan(int offset, int length) {
        insertSpan(spanCount, offset, length);
    }

    private void insertSpan(int at, int offset, int length) {
        if (spanCount == offsets.length) {
            offsets = Arrays.copyOf(offsets, spanCount * 2);
            lengths = Arrays.copyOf(lengths, spanCount * 2);
        }
        System.arraycopy(offsets, at, offsets, at + 1, spanCount - at);
        System.arraycopy(lengths, at, lengths, at + 1, spanCount - at);
        offsets[at] = offset;
        lengths[at] = length;
        spanCount++;
    }

    private void removeSpan(int at) {
        spanCount--;
        System.arraycopy(offsets, at + 1, offsets, at, spanCount - at);
        System.arraycopy(lengths, at + 1, lengths, at, spanCount - at);
    }

    private void insertBuckets(int at, int n) {
        if (size + n > counts.length) {
            int capacity = Math.max(counts.length * 2, size + n);
            counts = Arrays.copyOf(counts, capacity);
            compensation = compensation == null ? null : Arrays.copyOf(compensation, capacity);
        }
        shift(counts, at, at + n);
        Arrays.fill(counts, at, at + n, 0);
        if (compensation != null) {
            shift(compensation, at, at + n);
            Arrays.fill(compensation, at, at + n, 0);
        }
        size += n;
    }

    private void removeBuckets(int at, int n) {
        shift(counts, at + n, at);
        if (compensation != null) {
            shift(compensation, at + n, at);
        }
        size -= n;
    }

    private void shift(double[] values, int from, int to) {
        System.arraycopy(values, from, values, to, size - from);
    }

    private void insertBucket(int at, double count, double comp) {
        insertBuckets(at, 1);
        counts[at] = count;
        if (compensation != null) {
            compensation[at] = comp;
        }
    }

    private void appendBucket(double count, double comp) {
        insertBucket(size, count, comp);
    }

    private void addTo(int at, double count, double comp) {
        if (compensation == null) {
            counts[at] += count;
            return;
        }
        Kahan sum = new Kahan(counts[at], compensation[at]).add(count);
        if (comp != 0) {
            sum.add(comp);
        }
        counts[at] = sum.sum;
        compensation[at] = sum.compensation;
    }

    private boolean isEmptyBucket(int at) {
        return counts[at] == 0 && (compensation == null || compensation[at] == 0);
    }

    /** Adds the buckets of another histogram that lie above the zero threshold, negated for a subtraction. */
    void add(int schema, double threshold, boolean negative, Span[] otherSpans, double[] otherBuckets, double[] otherComp) {
        Cursor cursor = new Cursor();
        boolean belowThreshold = true;
        int index = 0;
        int bucket = 0;
        for (Span span : otherSpans) {
            index += span.offset();
            for (int j = 0; j < span.length(); j++, index++, bucket++) {
                if (belowThreshold && Bounds.isExponential(schema) && Bounds.exponential(index, schema) <= threshold) {
                    cursor.index = index;
                    continue;
                }
                belowThreshold = false;
                double count = otherBuckets[bucket];
                double comp = otherComp == null ? 0 : otherComp[bucket];
                add(cursor, index, negative ? -count : count, negative ? -comp : comp);
                cursor.index = index;
            }
        }
    }

    /** Where the last added bucket sits; buckets are added in ascending order, so the search continues from there. */
    private static final class Cursor {
        int span = -1;
        int bucket = -1;
        int inSpan;
        int index;
    }

    private void add(Cursor at, int index, double count, double comp) {
        if (at.span == -1) {
            if (spanCount == 0 || offsets[0] > index) {
                insertBucket(0, count, comp);
                if (spanCount > 0 && offsets[0] == index + 1) {
                    lengths[0]++;
                    offsets[0]--;
                    return;
                }
                insertSpan(0, index, 1);
                if (spanCount > 1) {
                    offsets[1] -= index + 1;
                }
                return;
            }
            if (offsets[0] == index) {
                addTo(0, count, comp);
                return;
            }
            at.span = 0;
            at.bucket = 0;
            at.inSpan = 0;
            at.index = offsets[0];
        }
        int delta = index - at.index;
        while (true) {
            int remaining = lengths[at.span] - at.inSpan;
            if (delta < remaining) {
                at.bucket += delta;
                at.inSpan += delta;
                addTo(at.bucket, count, comp);
                return;
            }
            delta -= remaining;
            at.bucket += remaining;
            at.span++;
            if (at.span < spanCount && delta >= offsets[at.span]) {
                delta -= offsets[at.span];
                at.inSpan = 0;
                continue;
            }
            insertBucket(at.bucket, count, comp);
            if (delta == 0) {
                if (at.span < spanCount) {
                    offsets[at.span]--;
                }
                at.span--;
                at.inSpan = lengths[at.span];
                lengths[at.span]++;
                return;
            }
            at.inSpan = 0;
            if (at.span < spanCount && delta == offsets[at.span] - 1) {
                offsets[at.span]--;
                lengths[at.span]++;
                return;
            }
            if (at.span < spanCount) {
                offsets[at.span] -= delta + 1;
            }
            insertSpan(at.span, delta, 1);
            return;
        }
    }

    /** The same buckets merged down to a lower resolution. */
    static BucketLayout reduce(Span[] spans, double[] buckets, double[] comp, int fromSchema, int toSchema) {
        BucketLayout out = new BucketLayout(spans.length, buckets.length, comp != null);
        int index = 0;
        int bucket = 0;
        int lastTarget = 0;
        for (int n = 0; n < spans.length; n++) {
            Span span = spans[n];
            if (n > 0 && span.offset() < 0) {
                throw Validation.negativeOffset(n, span);
            }
            index += span.offset();
            for (int j = 0; j < span.length(); j++, index++, bucket++) {
                if (bucket >= buckets.length) {
                    throw new HistogramException("have " + buckets.length + " buckets but spans need more: " + Validation.SPANS_MISMATCH);
                }
                double c = comp == null ? 0 : comp[bucket];
                int target = Bounds.targetIndex(index, fromSchema, toSchema);
                if (out.spanCount > 0 && target == lastTarget) {
                    out.merge(out.size - 1, buckets[bucket], c);
                    continue;
                }
                if (out.spanCount == 0) {
                    out.appendSpan(target, 1);
                } else if (target == lastTarget + 1) {
                    out.lengths[out.spanCount - 1]++;
                } else {
                    out.appendSpan(target - lastTarget - 1, 1);
                }
                out.appendBucket(buckets[bucket], c);
                lastTarget = target;
            }
        }
        if (bucket != buckets.length) {
            throw Validation.spansMismatch(bucket, buckets.length);
        }
        return out;
    }

    private void merge(int at, double count, double comp) {
        if (compensation == null) {
            counts[at] += count;
            return;
        }
        Kahan sum = new Kahan(counts[at], compensation[at]).add(count).add(comp);
        counts[at] = sum.sum;
        compensation[at] = sum.compensation;
    }

    /**
     * Drops empty buckets at the ends of spans and runs of more than {@code maxEmpty} inside them, and joins spans at
     * most {@code maxEmpty} buckets apart. {@code maxEmpty} of 0 is the canonical form results are compared in.
     */
    void compact(int maxEmpty) {
        joinAdjacentSpans();
        dropEmptySpans();
        if (spanCount == 0) {
            size = 0;
            return;
        }
        cutEmptyBuckets(maxEmpty);
        if (maxEmpty > 0 && size > 0) {
            bridgeSmallGaps(maxEmpty);
        }
    }

    private void joinAdjacentSpans() {
        int kept = 0;
        for (int i = 1; i < spanCount; i++) {
            if (offsets[i] == 0) {
                lengths[kept] += lengths[i];
                continue;
            }
            kept++;
            offsets[kept] = offsets[i];
            lengths[kept] = lengths[i];
        }
        spanCount = spanCount == 0 ? 0 : kept + 1;
    }

    private void dropEmptySpans() {
        int kept = 0;
        for (int i = 0; i < spanCount; i++) {
            if (lengths[i] == 0) {
                if (i + 1 < spanCount) {
                    offsets[i + 1] += offsets[i];
                }
                continue;
            }
            offsets[kept] = offsets[i];
            lengths[kept] = lengths[i];
            kept++;
        }
        spanCount = kept;
    }

    private void cutEmptyBuckets(int maxEmpty) {
        int bucket = 0;
        int span = 0;
        int inSpan = 0;
        while (bucket < size && span < spanCount) {
            int empty = 0;
            while (bucket + empty < size && inSpan + empty < lengths[span] && isEmptyBucket(bucket + empty)) {
                empty++;
            }
            if (empty == 0) {
                bucket++;
                inSpan++;
                if (inSpan >= lengths[span]) {
                    inSpan = 0;
                    span++;
                }
                continue;
            }
            if (inSpan > 0 && empty < lengths[span] - inSpan && empty <= maxEmpty) {
                bucket += empty;
                inSpan += empty;
                continue;
            }
            removeBuckets(bucket, empty);
            if (inSpan == 0) {
                if (empty == lengths[span]) {
                    int offset = offsets[span];
                    removeSpan(span);
                    if (span < spanCount) {
                        offsets[span] += offset + empty;
                    }
                } else {
                    lengths[span] -= empty;
                    offsets[span] += empty;
                }
                continue;
            }
            int tail = lengths[span] - inSpan - empty;
            lengths[span] = inSpan;
            span++;
            inSpan = 0;
            if (tail > 0) {
                insertSpan(span, empty, tail);
            } else if (span < spanCount) {
                offsets[span] += empty;
            }
        }
    }

    private void bridgeSmallGaps(int maxEmpty) {
        int bucket = lengths[0];
        int span = 1;
        while (span < spanCount) {
            int length = lengths[span];
            int offset = offsets[span];
            if (offset > maxEmpty) {
                bucket += length;
                span++;
                continue;
            }
            lengths[span - 1] += offset + length;
            removeSpan(span);
            insertBuckets(bucket, offset);
            bucket += offset + length;
        }
    }

    /**
     * Adds two histograms with different custom bounds on the bounds they share: a bucket goes to the first shared
     * bound that is not below its own.
     */
    static BucketLayout addMismatched(
        boolean negative, Span[] spansA, double[] bucketsA, double[] boundsA, double[] compA,
        Span[] spansB, double[] bucketsB, double[] boundsB, double[] shared
    ) {
        Kahan[] target = new Kahan[shared.length + 1];
        Arrays.setAll(target, i -> new Kahan());
        mapToBounds(target, false, spansA, bucketsA, boundsA, compA, shared);
        mapToBounds(target, negative, spansB, bucketsB, boundsB, null, shared);
        BucketLayout out = new BucketLayout(0, target.length, true);
        int last = -1;
        for (int i = 0; i < target.length; i++) {
            if (target[i].sum == 0 && target[i].compensation == 0) {
                continue;
            }
            if (out.spanCount > 0 && i == last + 1) {
                out.lengths[out.spanCount - 1]++;
            } else {
                out.appendSpan(out.spanCount > 0 ? i - last - 1 : i, 1);
            }
            out.appendBucket(target[i].sum, target[i].compensation);
            last = i;
        }
        return out;
    }

    private static void mapToBounds(
        Kahan[] target, boolean negative, Span[] spans, double[] buckets, double[] bounds, double[] comp, double[] shared
    ) {
        int source = 0;
        int bucket = 0;
        int next = 0;
        for (Span span : spans) {
            source += span.offset();
            for (int j = 0; j < span.length(); j++, source++, bucket++) {
                if (bucket >= buckets.length) {
                    continue;
                }
                int to = target.length - 1;
                if (source < bounds.length) {
                    while (next < shared.length && shared[next] < bounds[source]) {
                        next++;
                    }
                    if (next < shared.length) {
                        to = next;
                    }
                }
                target[to].add(negative ? -buckets[bucket] : buckets[bucket]);
                if (comp != null) {
                    target[to].add(comp[bucket]);
                }
            }
        }
    }
}
