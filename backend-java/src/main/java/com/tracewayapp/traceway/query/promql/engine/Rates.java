package com.tracewayapp.traceway.query.promql.engine;

import com.tracewayapp.traceway.query.promql.histogram.FloatHistogram;
import com.tracewayapp.traceway.query.promql.histogram.ResetHint;

/** {@code rate}, {@code increase} and {@code delta}, extrapolated to the ends of the range. */
final class Rates {
    private final RangeCall call;
    private final boolean counter;
    private final boolean perSecond;
    private final HistogramMath histogramMath;

    private Rates(RangeCall call, boolean counter, boolean perSecond) {
        this.call = call;
        this.counter = counter;
        this.perSecond = perSecond;
        this.histogramMath = new HistogramMath(call.query.annotations, call.metric.metricName(), call.position(0));
    }

    public static void rate(RangeCall call) {
        new Rates(call, true, true).run();
    }

    public static void increase(RangeCall call) {
        new Rates(call, true, false).run();
    }

    public static void delta(RangeCall call) {
        new Rates(call, false, false).run();
    }

    private void run() {
        if (call.isMixed()) {
            return;
        }
        if (call.range.anchored() || call.range.smoothed()) {
            ExtendedRates extended = new ExtendedRates(call, counter, perSecond, histogramMath);
            if (!call.histograms.isEmpty()) {
                extended.histograms();
            } else {
                extended.floats();
            }
        } else if (!call.histograms.isEmpty()) {
            histograms();
        } else if (!call.floats.isEmpty()) {
            floats();
        }
    }

    private void floats() {
        FloatPoints points = call.floats;
        int last = points.size() - 1;
        double difference = points.value(last) - points.value(0);
        if (counter) {
            boolean overlaps = false;
            for (int i = 1; i <= last; i++) {
                double previous = points.value(i - 1);
                if (!overlaps && StartTimes.overlaps(points.start(i - 1), points.time(i - 1), points.start(i))) {
                    call.annotate(Annotation.startTimeOverlap(call.metric.metricName(), call.position(0)));
                    overlaps = true;
                }
                if (points.value(i) < previous
                    || StartTimes.isReset(points.start(i - 1), points.time(i - 1), points.start(i), points.time(i))) {
                    difference += previous;
                }
            }
        }
        long start = points.start(0);
        long first = points.time(0);
        long end = points.time(last);
        if (startsInside(start, first)) {
            difference += points.value(0);
            call.emit(difference * factor(last, start, end, 0));
        } else if (last > 0) {
            double toStart = seconds(first - call.rangeStart());
            double sampled = seconds(end - first);
            // A counter cannot have been below zero, which bounds how far back it can be extended.
            double toZero = counter && difference > 0 && points.value(0) >= 0
                ? sampled * (points.value(0) / difference) : Double.POSITIVE_INFINITY;
            call.emit(difference * factor(last, first, end, extended(toStart, sampled / last, toZero)));
        }
    }

    private void histograms() {
        HistogramPoints points = call.histograms;
        int last = points.size() - 1;
        FloatHistogram difference = null;
        if (last > 0) {
            difference = difference(points);
            if (difference == null) {
                return;
            }
        }
        long start = points.start(0);
        long first = points.time(0);
        long end = points.time(last);
        if (startsInside(start, first)) {
            if (difference == null) {
                difference = points.value(0).copy();
            } else if (!histogramMath.add(difference, points.value(0))) {
                return;
            }
            call.emit(difference.multiply(factor(last, start, end, 0)));
        } else if (last > 0) {
            double toStart = seconds(first - call.rangeStart());
            double sampled = seconds(end - first);
            double firstCount = points.value(0).count();
            double toZero = counter && difference.count() > 0 && firstCount >= 0
                ? sampled * (firstCount / difference.count()) : Double.POSITIVE_INFINITY;
            call.emit(difference.multiply(factor(last, first, end, extended(toStart, sampled / last, toZero))));
        }
    }

    /** Whether the counter is known to have started from zero within the range. */
    private boolean startsInside(long start, long firstTime) {
        return counter && start != 0 && start > call.rangeStart() && start < firstTime;
    }

    private static double seconds(long millis) {
        return millis / 1000.0;
    }

    /** How far the samples extend back to the start of the range: to it, or half an interval if it is too far away. */
    private static double extended(double toStart, double interval, double toZero) {
        double duration = toStart >= interval * 1.1 ? interval / 2 : toStart;
        return toZero < duration ? toZero : duration;
    }

    /** What the difference between the samples is scaled by; {@code from} is where they are taken to begin. */
    private double factor(int intervals, long from, long end, double toStart) {
        double sampled = seconds(end - from);
        double interval = intervals == 0 ? 0
            : seconds(end - firstTime()) / intervals;
        double toEnd = seconds(call.rangeEnd() - end);
        if (toEnd >= interval * 1.1) {
            toEnd = interval / 2;
        }
        double factor = sampled == 0 ? 1 : (sampled + toStart + toEnd) / sampled;
        return perSecond ? factor / call.rangeSeconds() : factor;
    }

    private long firstTime() {
        return call.histograms.isEmpty() ? call.floats.time(0) : call.histograms.time(0);
    }

    /** The last histogram minus the first, with the values lost at counter resets added; null when they do not mix. */
    private FloatHistogram difference(HistogramPoints points) {
        // A range that does not mix has that as its only remark.
        Annotations remarks = new Annotations();
        HistogramMath math = new HistogramMath(remarks, call.metric.metricName(), call.position(0));
        FloatHistogram result = difference(points, math, remarks);
        if (result == null) {
            histogramMath.noteMixedSchemas();
        } else {
            call.query.annotations.addAll(remarks);
        }
        return result;
    }

    private FloatHistogram difference(HistogramPoints points, HistogramMath math, Annotations remarks) {
        FloatHistogram previous = points.value(0);
        FloatHistogram last = points.value(points.size() - 1);
        boolean custom = previous.usesCustomBuckets();
        if (counter && (previous.hint() == ResetHint.GAUGE || last.hint() == ResetHint.GAUGE)) {
            math.noteNotCounter();
        }
        if (counter) {
            FloatHistogram second = points.value(1);
            if (isReset(points, 1) || second.detectReset(previous)) {
                previous = new FloatHistogram(ResetHint.UNKNOWN, second.schema(), 0, 0, 0, 0, null, null, null, null,
                    second.customValues());
                custom = second.usesCustomBuckets();
            }
        }
        if (last.usesCustomBuckets() != custom) {
            call.query.annotations.addAll(remarks);
            return null;
        }
        int schema = Math.min(last.schema(), previous.schema());
        for (int i = 1; counter && i < points.size() - 1; i++) {
            FloatHistogram h = points.value(i);
            if (h.hint() == ResetHint.GAUGE) {
                math.noteNotCounter();
            }
            schema = Math.min(schema, h.schema());
            if (h.usesCustomBuckets() != custom) {
                return null;
            }
        }
        FloatHistogram result = last.copyToSchema(schema);
        if (!math.subtract(result, previous)) {
            return null;
        }
        if (counter) {
            boolean overlaps = false;
            for (int i = 1; i < points.size(); i++) {
                FloatHistogram h = points.value(i);
                if (!overlaps && StartTimes.overlaps(points.start(i - 1), points.time(i - 1), points.start(i))) {
                    remarks.add(Annotation.startTimeOverlap(call.metric.metricName(), call.position(0)));
                    overlaps = true;
                }
                if ((isReset(points, i) || h.detectReset(previous)) && !math.add(result, previous)) {
                    return null;
                }
                previous = h;
            }
        } else if (points.value(0).hint() != ResetHint.GAUGE || last.hint() != ResetHint.GAUGE) {
            math.noteNotGauge();
        }
        return result.setHint(ResetHint.GAUGE).compact(0);
    }

    private static boolean isReset(HistogramPoints points, int i) {
        return StartTimes.isReset(points.start(i - 1), points.time(i - 1), points.start(i), points.time(i));
    }

    /** {@code irate} and {@code idelta}: the last two samples only. */
    static void instant(RangeCall call, boolean isRate) {
        FloatPoints floats = call.floats;
        HistogramPoints histograms = call.histograms;
        if (floats.size() + histograms.size() < 2) {
            return;
        }
        int f = floats.size() - 1;
        int h = histograms.size() - 1;
        Point last = isFloatLater(floats, f, histograms, h) ? Point.of(floats, f--) : Point.of(histograms, h--);
        Point previous = isFloatLater(floats, f, histograms, h) ? Point.of(floats, f) : Point.of(histograms, h);
        double seconds = seconds(last.time() - previous.time());
        if (seconds == 0) {
            return;
        }
        boolean reset = last.isResetSince(previous);
        if (last.histogram() == null && previous.histogram() == null) {
            double value = last.value();
            if (!isRate || !(last.value() < previous.value() || reset)) {
                value -= previous.value();
            }
            call.emit(isRate ? value / seconds : value);
            return;
        }
        HistogramMath math = new HistogramMath(call.query.annotations, call.metric.metricName(), call.position(0));
        if (last.histogram() == null || previous.histogram() == null) {
            call.annotate(Annotation.mixedFloatsAndHistograms(call.metric.metricName(), call.position(0)));
            return;
        }
        boolean bothGauges = last.histogram().hint() == ResetHint.GAUGE && previous.histogram().hint() == ResetHint.GAUGE;
        boolean noGauge = last.histogram().hint() != ResetHint.GAUGE && previous.histogram().hint() != ResetHint.GAUGE;
        if (isRate && !noGauge) {
            math.noteNotCounter();
        }
        if (!isRate && !bothGauges) {
            math.noteNotGauge();
        }
        FloatHistogram result = last.histogram().copy();
        if ((!isRate || !reset && !last.histogram().detectReset(previous.histogram())) && !math.subtract(result, previous.histogram())) {
            return;
        }
        result = result.setHint(ResetHint.GAUGE).compact(0);
        call.emit(isRate ? result.divide(seconds) : result);
    }

    private static boolean isFloatLater(FloatPoints floats, int f, HistogramPoints histograms, int h) {
        return h < 0 || f >= 0 && floats.time(f) > histograms.time(h);
    }
}
