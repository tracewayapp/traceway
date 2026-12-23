package com.tracewayapp.traceway.queries.promql.engine;

import com.tracewayapp.traceway.queries.promql.histogram.FloatHistogram;
import com.tracewayapp.traceway.queries.promql.histogram.ResetHint;

/** Rates of an {@code anchored} or {@code smoothed} range, whose ends take their values from the samples around them. */
final class ExtendedRates {
    private final RangeCall call;
    private final boolean counter;
    private final boolean perSecond;
    private final HistogramMath math;
    private final boolean smoothed;
    private final long rangeStart;
    private final long rangeEnd;
    private final long reach;

    ExtendedRates(RangeCall call, boolean counter, boolean perSecond, HistogramMath math) {
        this.call = call;
        this.counter = counter;
        this.perSecond = perSecond;
        this.math = math;
        this.smoothed = call.range.smoothed();
        this.rangeStart = call.rangeStart();
        this.rangeEnd = call.rangeEnd();
        this.reach = rangeStart - call.query.lookback;
    }

    void floats() {
        FloatPoints points = call.floats;
        RangeEnds ends = new RangeEnds(points, rangeStart, rangeEnd, reach, smoothed, counter);
        if (ends.isEmpty() || smoothed && ends.isTooLate()) {
            return;
        }
        RangeEnds.End left = ends.left();
        RangeEnds.End right = ends.right();
        double result = right.value() - left.value();
        if (counter) {
            result += lostAtResets(left, right, ends.inside());
        }
        call.emit(perSecond ? result / call.rangeSeconds() : result);
    }

    private double lostAtResets(RangeEnds.End left, RangeEnds.End right, FloatPoints points) {
        double lost = 0;
        Point previous = new Point(rangeStart, left.start(), left.value(), null);
        for (int i = 0; i <= points.size(); i++) {
            Point point = i < points.size() ? Point.of(points, i) : new Point(rangeEnd, right.start(), right.value(), null);
            if (point.value() < previous.value() || point.isResetSince(previous)) {
                lost += previous.value();
            }
            previous = point;
        }
        return lost;
    }

    void histograms() {
        HistogramPoints points = call.histograms;
        int last = points.size() - 1;
        int first = Math.max(0, Math.min(last, points.firstAfter(rangeStart)) - 1);
        if (smoothed) {
            last = Math.min(last, points.firstAfter(rangeEnd - 1));
        }
        if (points.time(last) <= rangeStart || smoothed && points.time(first) > rangeEnd
            || !math.validate(points.slice(first, last + 1), counter)) {
            return;
        }
        FloatHistogram left = smoothed && points.time(first) < rangeStart
            ? between(points, first, rangeStart) : points.value(first).copy();
        if (left == null) {
            return;
        }
        FloatHistogram right = smoothed && last > 0 && points.time(last) > rangeEnd
            ? between(points, last - 1, rangeEnd) : points.value(last).copy();
        if (right == null) {
            return;
        }
        if (!counter && (left.hint() != ResetHint.GAUGE || right.hint() != ResetHint.GAUGE)) {
            math.noteNotGauge();
        }
        FloatHistogram result = right.copy();
        if (!math.subtract(result, left) || counter && !addLostAtResets(result, points, first, last, left, right)) {
            return;
        }
        if (perSecond) {
            result.divide(call.rangeSeconds());
        }
        call.emit(result.setHint(ResetHint.GAUGE).compact(0));
    }

    private FloatHistogram between(HistogramPoints points, int i, long time) {
        return math.interpolate(points.value(i), points.time(i), points.value(i + 1), points.time(i + 1), time, counter);
    }

    private boolean addLostAtResets(
        FloatHistogram result, HistogramPoints points, int first, int last, FloatHistogram left, FloatHistogram right
    ) {
        int from = first + 1;
        FloatHistogram previous = left;
        if (smoothed && points.time(first) < rangeStart && points.value(first + 1).detectReset(points.value(first))) {
            // The value at the start was already taken from after this reset.
            previous = points.value(first + 1);
            from++;
        }
        if (from > last) {
            return true;
        }
        FloatHistogram lost = null;
        for (int i = from; i <= last; i++) {
            FloatHistogram next = i == last ? right : points.value(i);
            if (next.detectReset(previous)) {
                if (lost == null) {
                    lost = previous.copy();
                } else if (!math.add(lost, previous)) {
                    return false;
                }
            }
            previous = next;
        }
        return lost == null || math.add(result, lost);
    }
}
