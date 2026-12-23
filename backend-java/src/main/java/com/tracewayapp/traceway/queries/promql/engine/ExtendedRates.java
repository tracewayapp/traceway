package com.tracewayapp.traceway.queries.promql.engine;

import com.tracewayapp.traceway.queries.promql.histogram.FloatHistogram;
import com.tracewayapp.traceway.queries.promql.histogram.ResetHint;

/** Rates of an {@code anchored} or {@code smoothed} range, whose ends take their values from the samples around them. */
final class ExtendedRates {
    /** A value at one end of the range and when the counter behind it started. */
    private record End(double value, long start) {}

    private record Point(long time, double value) {}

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
        int last = points.size() - 1;
        int first = Math.max(0, Math.min(last, points.firstAfter(rangeStart)) - 1);
        if (smoothed) {
            last = Math.min(last, points.firstAfter(rangeEnd - 1));
        }
        if (points.time(last) <= rangeStart) {
            return;
        }
        long firstTime = points.time(first);
        if (smoothed && firstTime > rangeEnd) {
            long start = points.start(first);
            if (!counter || !StartTimes.isResetAfter(reach, start, firstTime) || StartTimes.isResetAfter(rangeEnd, start, firstTime)) {
                return;
            }
        }
        End left = left(points, first);
        End right = right(points, last);
        double result = right.value - left.value;
        if (counter) {
            if (points.time(first) <= rangeStart) {
                first++;
            }
            if (points.time(last) >= rangeEnd) {
                last--;
            }
            result += lostAtResets(left, right, points, first, last);
        }
        call.emit(perSecond ? result / call.rangeSeconds() : result);
    }

    private End left(FloatPoints points, int first) {
        long time = points.time(first);
        double value = points.value(first);
        long start = points.start(first);
        if (time == rangeStart) {
            return new End(value, start);
        }
        long known = start > rangeStart ? 0 : start;
        if (time > rangeStart) {
            if (!counter || !StartTimes.isResetAfter(reach, start, time)) {
                return new End(value, known);
            }
            boolean startsInRange = StartTimes.isResetAfter(rangeStart, start, time);
            return new End(smoothed && !startsInRange
                ? interpolate(new Point(start, 0), new Point(time, value), rangeStart) : 0, known);
        }
        Point before = new Point(time, value);
        Point after = new Point(points.time(first + 1), points.value(first + 1));
        long nextStart = points.start(first + 1);
        if (counter && StartTimes.isResetAfter(rangeStart, nextStart, after.time)) {
            after = new Point(nextStart, 0);
        } else if (counter && StartTimes.isReset(start, before.time, nextStart, after.time)) {
            before = new Point(nextStart, 0);
            known = nextStart;
        }
        return new End(smoothed ? interpolate(before, after, rangeStart) : before.value, known);
    }

    private End right(FloatPoints points, int last) {
        long time = points.time(last);
        double value = points.value(last);
        long start = points.start(last);
        long known = start > rangeEnd ? 0 : start;
        if (time <= rangeEnd) {
            return new End(value, known);
        }
        if (last == 0) {
            if (!counter || !StartTimes.isResetAfter(reach, start, time)) {
                return new End(value, known);
            }
            boolean startsAfter = StartTimes.isResetAfter(rangeEnd, start, time);
            return new End(smoothed && !startsAfter
                ? interpolate(new Point(start, 0), new Point(time, value), rangeEnd) : 0, known);
        }
        Point after = new Point(time, value);
        Point before = new Point(points.time(last - 1), points.value(last - 1));
        long previousStart = points.start(last - 1);
        if (counter && StartTimes.isResetAfter(rangeEnd, start, time)) {
            after = new Point(start, 0);
            known = previousStart;
        } else if (counter && StartTimes.isReset(previousStart, before.time, start, time)) {
            before = new Point(start, 0);
        }
        return new End(smoothed ? interpolate(before, after, rangeEnd) : before.value, known);
    }

    private double interpolate(Point a, Point b, long time) {
        double from = counter && b.value < a.value ? 0 : a.value;
        return from + (b.value - from) * (time - a.time) / (b.time - a.time);
    }

    private double lostAtResets(End left, End right, FloatPoints points, int first, int last) {
        double lost = 0;
        double previous = left.value;
        long previousTime = rangeStart;
        long previousStart = left.start;
        for (int i = first; i <= last; i++) {
            if (points.value(i) < previous
                || StartTimes.isReset(previousStart, previousTime, points.start(i), points.time(i))) {
                lost += previous;
            }
            previous = points.value(i);
            previousTime = points.time(i);
            previousStart = points.start(i);
        }
        if (right.value < previous || StartTimes.isReset(previousStart, previousTime, right.start, rangeEnd)) {
            lost += previous;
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
