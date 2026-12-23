package com.tracewayapp.traceway.queries.promql.engine;

/** The values at the ends of an {@code anchored} or {@code smoothed} range, taken from the floats in and around it. */
final class RangeEnds {
    /** A value at one end and when the counter behind it started. */
    record End(double value, long start) {}

    private record Value(long time, double value) {}

    private final FloatPoints points;
    private final long rangeStart;
    private final long rangeEnd;
    private final long reach;
    private final boolean smoothed;
    private final boolean counter;
    private final int first;
    private final int last;

    /** {@code reach} is the time after which the points were read. */
    RangeEnds(FloatPoints points, long rangeStart, long rangeEnd, long reach, boolean smoothed, boolean counter) {
        this.points = points;
        this.rangeStart = rangeStart;
        this.rangeEnd = rangeEnd;
        this.reach = reach;
        this.smoothed = smoothed;
        this.counter = counter;
        int newest = points.size() - 1;
        first = Math.max(0, Math.min(newest, points.firstAfter(rangeStart)) - 1);
        last = smoothed ? Math.min(newest, points.firstAfter(rangeEnd - 1)) : newest;
    }

    /** Whether every point is at or before the start. */
    boolean isEmpty() {
        return points.time(last) <= rangeStart;
    }

    /** Whether the points begin after the range and say nothing about a value in it. */
    boolean isTooLate() {
        long time = points.time(first);
        long start = points.start(first);
        return time > rangeEnd && (!counter
            || !StartTimes.isResetAfter(reach, start, time) || StartTimes.isResetAfter(rangeEnd, start, time));
    }

    /** The points strictly between the ends. */
    FloatPoints inside() {
        int from = points.time(first) <= rangeStart ? first + 1 : first;
        int to = points.time(last) >= rangeEnd ? last : last + 1;
        return points.slice(from, Math.max(from, to));
    }

    /** The points of the range with one at each end. */
    FloatPoints extended() {
        FloatPoints inside = inside();
        FloatPoints extended = new FloatPoints(inside.size() + 2);
        extended.add(rangeStart, left().value);
        for (int i = 0; i < inside.size(); i++) {
            extended.add(inside.time(i), inside.value(i));
        }
        extended.add(rangeEnd, right().value);
        return extended;
    }

    End left() {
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
                ? interpolate(new Value(start, 0), new Value(time, value), rangeStart) : 0, known);
        }
        Value before = new Value(time, value);
        Value after = new Value(points.time(first + 1), points.value(first + 1));
        long nextStart = points.start(first + 1);
        if (counter && StartTimes.isResetAfter(rangeStart, nextStart, after.time)) {
            after = new Value(nextStart, 0);
        } else if (counter && StartTimes.isReset(start, before.time, nextStart, after.time)) {
            before = new Value(nextStart, 0);
            known = nextStart;
        }
        return new End(smoothed ? interpolate(before, after, rangeStart) : before.value, known);
    }

    End right() {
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
                ? interpolate(new Value(start, 0), new Value(time, value), rangeEnd) : 0, known);
        }
        Value after = new Value(time, value);
        Value before = new Value(points.time(last - 1), points.value(last - 1));
        long previousStart = points.start(last - 1);
        if (counter && StartTimes.isResetAfter(rangeEnd, start, time)) {
            after = new Value(start, 0);
            known = previousStart;
        } else if (counter && StartTimes.isReset(previousStart, before.time, start, time)) {
            before = new Value(start, 0);
        }
        return new End(smoothed ? interpolate(before, after, rangeEnd) : before.value, known);
    }

    private double interpolate(Value a, Value b, long time) {
        double from = counter && b.value < a.value ? 0 : a.value;
        return from + (b.value - from) * (time - a.time) / (b.time - a.time);
    }
}
