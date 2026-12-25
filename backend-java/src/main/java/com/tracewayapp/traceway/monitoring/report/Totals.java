package com.tracewayapp.traceway.monitoring.report;

import com.tracewayapp.traceway.monitoring.Monitoring;
import java.util.HashMap;
import java.util.Map;

/**
 * Turns running totals into what was added since the previous report. The first reading only sets the baseline: its delta
 * would be everything since the process started.
 */
final class Totals {
    private record Series(String metric, Map<String, String> tags) {}

    private final Map<Series, Double> previous = new HashMap<>();

    void report(String metric, double total) {
        report(metric, total, Map.of());
    }

    void report(String metric, double total, Map<String, String> tags) {
        Double before = previous.put(new Series(metric, tags), total);
        if (before != null) {
            Monitoring.metric(metric, added(before, total), tags);
        }
    }

    /** A total below the previous one was reset, so all of it is new. */
    static double added(double before, double now) {
        return now < before ? now : now - before;
    }
}
