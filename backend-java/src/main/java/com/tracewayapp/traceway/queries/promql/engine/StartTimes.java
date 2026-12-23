package com.tracewayapp.traceway.queries.promql.engine;

/** What the start times of a counter's samples say about resets between them. All times are 0 when unknown. */
final class StartTimes {
    private StartTimes() {}

    static boolean isReset(long previousStart, long previousTime, long start, long time) {
        if (previousStart == start || start == 0 || start >= time || start < previousTime) {
            return false;
        }
        if (start > previousTime) {
            return true;
        }
        return previousStart <= previousTime && previousStart != 0 && previousStart != previousTime;
    }

    static boolean isResetAfter(long t, long start, long time) {
        return start > t && time > t && isReset(t, t, start, time);
    }

    static boolean overlaps(long previousStart, long previousTime, long start) {
        return start != 0 && start < previousTime && start != previousStart;
    }
}
