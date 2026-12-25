package com.tracewayapp.traceway.query.promql.engine;

import com.tracewayapp.traceway.query.promql.histogram.FloatHistogram;
import com.tracewayapp.traceway.query.promql.histogram.HistogramException;
import com.tracewayapp.traceway.query.promql.histogram.Kahan;
import com.tracewayapp.traceway.util.FloatText;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** The functions that reduce the samples of a range to one value, apart from rates. */
final class OverTime {
    /** Whether a value replaces the best one so far. */
    @FunctionalInterface
    interface Better {
        boolean test(double value, double best);
    }

    private static final int LEFT_POINT = 0;
    private static final int RIGHT_POINT = 1;
    private static final int TRAPEZOIDAL = 2;

    private OverTime() {}

    public static void count(RangeCall call) {
        call.emit(call.floats.size() + call.histograms.size());
    }

    public static void present(RangeCall call) {
        call.emit(1);
    }

    public static void average(RangeCall call) {
        if (call.isMixed()) {
            return;
        }
        if (call.floats.isEmpty()) {
            Aggregation.HistogramMean mean = new Aggregation.HistogramMean();
            reduceHistograms(call, mean::start, mean::add, () -> mean.result(call.histograms.size()));
            return;
        }
        Aggregation.FloatMean mean = new Aggregation.FloatMean();
        for (int i = 0; i < call.floats.size(); i++) {
            mean.add(call.floats.value(i), i + 1);
        }
        call.emit(mean.result(call.floats.size()));
    }

    public static void sum(RangeCall call) {
        if (call.isMixed()) {
            return;
        }
        if (call.floats.isEmpty()) {
            HistogramSum sum = new HistogramSum();
            reduceHistograms(call, sum::start, sum::add, sum::result);
            return;
        }
        Kahan sum = new Kahan();
        for (int i = 0; i < call.floats.size(); i++) {
            sum.add(call.floats.value(i));
        }
        call.emit(total(sum));
    }

    private static double total(Kahan sum) {
        return Double.isInfinite(sum.sum) ? sum.sum : sum.total();
    }

    private static final class HistogramSum {
        private FloatHistogram sum;
        private FloatHistogram compensation;

        void start(FloatHistogram first) {
            sum = first;
        }

        boolean add(FloatHistogram h, double count) {
            FloatHistogram.AddResult result = sum.kahanAdd(h, compensation);
            compensation = result.compensation();
            return result.boundsReconciled();
        }

        FloatHistogram result() {
            if (compensation != null) {
                sum.add(compensation);
            }
            return sum;
        }
    }

    private interface Adder {
        boolean add(FloatHistogram h, double count);
    }

    private static void reduceHistograms(
        RangeCall call, Consumer<FloatHistogram> start, Adder adder,
        Supplier<FloatHistogram> result
    ) {
        HistogramPoints points = call.histograms;
        Aggregation.ResetHints hints = new Aggregation.ResetHints();
        boolean reconciled = false;
        FloatHistogram total;
        try {
            start.accept(points.value(0).copy());
            hints.see(points.value(0));
            for (int i = 1; i < points.size(); i++) {
                hints.see(points.value(i));
                reconciled |= adder.add(points.value(i), i + 1);
            }
            total = result.get();
        } catch (HistogramException e) {
            if (!e.incompatibleSchema()) {
                throw e;
            }
            call.annotate(Annotation.mixedBucketSchemas(call.metric.metricName(), call.position(0)));
            return;
        }
        if (hints.collide()) {
            call.annotate(Annotation.resetCollision(Annotation.Operation.AGGREGATION, call.position(0)));
        }
        if (reconciled) {
            call.annotate(Annotation.reconciledBounds(Annotation.Operation.AGGREGATION, call.position(0)));
        }
        call.emit(total);
    }

    public static void first(RangeCall call) {
        FloatPoints floats = call.floats;
        HistogramPoints histograms = call.histograms;
        if (histograms.isEmpty() || !floats.isEmpty() && floats.time(0) < histograms.time(0)) {
            call.emit(floats.value(0));
        } else {
            call.emit(histograms.value(0).copy());
        }
    }

    public static void last(RangeCall call) {
        int f = call.floats.size() - 1;
        int h = call.histograms.size() - 1;
        if (h < 0 || f >= 0 && call.histograms.time(h) < call.floats.time(f)) {
            call.emit(call.floats.value(f));
        } else {
            call.emit(call.histograms.value(h).copy());
        }
    }

    public static void timeOfFirst(RangeCall call) {
        long f = call.floats.isEmpty() ? Long.MAX_VALUE : call.floats.time(0);
        long h = call.histograms.isEmpty() ? Long.MAX_VALUE : call.histograms.time(0);
        call.emit(Math.min(f, h) / 1000.0);
    }

    public static void timeOfLast(RangeCall call) {
        long f = call.floats.isEmpty() ? Long.MIN_VALUE : call.floats.time(call.floats.size() - 1);
        long h = call.histograms.isEmpty() ? Long.MIN_VALUE : call.histograms.time(call.histograms.size() - 1);
        call.emit(Math.max(f, h) / 1000.0);
    }

    /** The best value of the range, or the time of the last sample that has it. */
    static RangeCall.Function best(Better better, boolean time) {
        return call -> {
            FloatPoints floats = call.floats;
            if (floats.isEmpty()) {
                return;
            }
            call.noteIgnoredHistograms();
            int best = 0;
            for (int i = 0; i < floats.size(); i++) {
                if (Double.isNaN(floats.value(best)) || better.test(floats.value(i), floats.value(best))) {
                    best = i;
                }
            }
            call.emit(time ? floats.time(best) / 1000.0 : floats.value(best));
        };
    }

    private static double[] values(FloatPoints floats) {
        double[] values = new double[floats.size()];
        for (int i = 0; i < values.length; i++) {
            values[i] = floats.value(i);
        }
        return values;
    }

    public static void quantile(RangeCall call) {
        if (call.floats.isEmpty()) {
            return;
        }
        double q = call.scalars[0];
        if (!(q >= 0 && q <= 1)) {
            call.annotate(Annotation.invalidQuantile(q, call.position(0)));
        }
        call.noteIgnoredHistograms();
        call.emit(Quantiles.of(q, values(call.floats), call.floats.size()));
    }

    public static void medianDeviation(RangeCall call) {
        if (call.floats.isEmpty()) {
            return;
        }
        call.noteIgnoredHistograms();
        double[] values = values(call.floats);
        for (double value : values) {
            if (Double.isNaN(value)) {
                call.emit(Double.NaN);
                return;
            }
        }
        double median = Quantiles.of(0.5, values, values.length);
        for (int i = 0; i < values.length; i++) {
            values[i] = Math.abs(values[i] - median);
        }
        call.emit(Quantiles.of(0.5, values, values.length));
    }

    static void variance(RangeCall call, boolean root) {
        if (call.floats.isEmpty()) {
            return;
        }
        call.noteIgnoredHistograms();
        Kahan mean = new Kahan();
        Kahan squares = new Kahan();
        int n = call.floats.size();
        for (int i = 0; i < n; i++) {
            double value = call.floats.value(i);
            double delta = value - mean.total();
            mean.add(delta / (i + 1));
            squares.add(delta * (value - mean.total()));
        }
        double variance = squares.total() / n;
        call.emit(root ? Math.sqrt(variance) : variance);
    }

    public static void integral(RangeCall call) {
        FloatPoints floats = call.floats;
        if (floats.isEmpty()) {
            return;
        }
        call.noteIgnoredHistograms();
        int strategy = TRAPEZOIDAL;
        if (call.scalars.length > 0) {
            double asked = call.scalars[0];
            if (asked == LEFT_POINT || asked == RIGHT_POINT || asked == TRAPEZOIDAL) {
                strategy = (int) asked;
            } else {
                call.annotate(Annotation.invalidIntegralStrategy(asked, call.position(1)));
            }
        }
        Kahan sum = new Kahan();
        for (int i = 1; i < floats.size(); i++) {
            double left = zeroForNaN(floats.value(i - 1));
            double right = zeroForNaN(floats.value(i));
            Kahan height = switch (strategy) {
                case LEFT_POINT -> new Kahan(left, 0);
                case RIGHT_POINT -> new Kahan(right, 0);
                default -> middle(left, right);
            };
            if (height.sum != 0 || height.compensation != 0) {
                double seconds = (floats.time(i) - floats.time(i - 1)) / 1000.0;
                sum = new Kahan(sum.sum, sum.compensation + height.compensation * seconds).add(height.sum * seconds);
            }
        }
        call.emit(total(sum));
    }

    private static double zeroForNaN(double v) {
        return Double.isNaN(v) ? 0 : v;
    }

    private static Kahan middle(double left, double right) {
        Kahan sum = new Kahan(left, 0).add(right);
        if (Double.isInfinite(sum.sum) && !Double.isInfinite(left) && !Double.isInfinite(right)) {
            return new Kahan(left / 2, 0).add(right / 2);
        }
        return new Kahan(sum.sum / 2, sum.compensation / 2);
    }

    public static void smooth(RangeCall call) {
        double smoothing = call.scalars[0];
        double trendFactor = call.scalars[1];
        if (smoothing <= 0 || smoothing >= 1) {
            throw QueryException.execution(
                "invalid smoothing factor. Expected: 0 < sf < 1, got: " + FloatText.f(smoothing, 6));
        }
        if (trendFactor <= 0 || trendFactor >= 1) {
            throw QueryException.execution("invalid trend factor. Expected: 0 < tf < 1, got: " + FloatText.f(trendFactor, 6));
        }
        FloatPoints floats = call.floats;
        if (!floats.isEmpty()) {
            call.noteIgnoredHistograms();
        }
        if (floats.size() < 2) {
            return;
        }
        double previous = 0;
        double current = floats.value(0);
        double trend = floats.value(1) - floats.value(0);
        for (int i = 1; i < floats.size(); i++) {
            if (i > 1) {
                trend = trendFactor * (current - previous) + (1 - trendFactor) * trend;
            }
            double next = smoothing * floats.value(i) + (1 - smoothing) * (current + trend);
            previous = current;
            current = next;
        }
        call.emit(current);
    }

    private record Line(double slope, double intercept) {}

    private static Line regression(FloatPoints floats, long interceptTime) {
        Kahan sumX = new Kahan();
        Kahan sumY = new Kahan();
        Kahan sumXY = new Kahan();
        Kahan sumX2 = new Kahan();
        double initial = floats.value(0);
        boolean constant = true;
        for (int i = 0; i < floats.size(); i++) {
            double x = (floats.time(i) - interceptTime) / 1e3;
            double y = floats.value(i);
            constant &= i == 0 || y == initial;
            sumX.add(x);
            sumY.add(y);
            sumXY.add(x * y);
            sumX2.add(x * x);
        }
        if (constant) {
            return Double.isInfinite(initial) ? new Line(Double.NaN, Double.NaN) : new Line(0, initial);
        }
        double n = floats.size();
        double covariance = sumXY.total() - sumX.total() * sumY.total() / n;
        double variance = sumX2.total() - sumX.total() * sumX.total() / n;
        double slope = covariance / variance;
        return new Line(slope, sumY.total() / n - slope * sumX.total() / n);
    }

    public static void derivative(RangeCall call) {
        if (!call.floats.isEmpty()) {
            call.noteIgnoredHistograms();
        }
        if (call.floats.size() >= 2) {
            call.emit(regression(call.floats, call.floats.time(0)).slope);
        }
    }

    public static void predictLinear(RangeCall call) {
        if (!call.floats.isEmpty()) {
            call.noteIgnoredHistograms();
        }
        if (call.floats.size() >= 2) {
            Line line = regression(call.floats, call.time);
            call.emit(line.slope * call.scalars[0] + line.intercept);
        }
    }

    public static void changes(RangeCall call) {
        countPairs(call, (previous, point) -> {
            if (previous.histogram() == null && point.histogram() == null) {
                return point.value() != previous.value() && !(Double.isNaN(point.value()) && Double.isNaN(previous.value()));
            }
            return previous.histogram() == null || point.histogram() == null || !point.histogram().sameAs(previous.histogram());
        });
    }

    public static void resets(RangeCall call) {
        countPairs(call, (previous, point) -> {
            if (previous.histogram() == null != (point.histogram() == null)) {
                return true;
            }
            return point.isResetSince(previous)
                || (point.histogram() == null ? point.value() < previous.value()
                    : point.histogram().detectReset(previous.histogram()));
        });
    }

    /** Counts the neighbouring samples of either kind that pass a test. */
    private static void countPairs(RangeCall call, BiPredicate<Point, Point> test) {
        FloatPoints floats = call.floats;
        HistogramPoints histograms = call.histograms;
        int f = 0;
        int h = 0;
        if (call.range.anchored()) {
            // Begins with the last sample at or before the start of the range.
            f = floats.firstAfter(call.rangeStart());
            h = histograms.firstAfter(call.rangeStart());
            if (f >= floats.size() && h >= histograms.size()) {
                return;
            }
            if (f > 0 && (h == 0 || floats.time(f - 1) >= histograms.time(h - 1))) {
                f--;
            } else if (h > 0) {
                h--;
            }
        }
        int count = 0;
        Point previous = null;
        while (f < floats.size() || h < histograms.size()) {
            boolean isFloat = h >= histograms.size() || f < floats.size() && floats.time(f) < histograms.time(h);
            Point point = isFloat ? Point.of(floats, f++) : Point.of(histograms, h++);
            if (previous != null && test.test(previous, point)) {
                count++;
            }
            previous = point;
        }
        call.emit(count);
    }
}
