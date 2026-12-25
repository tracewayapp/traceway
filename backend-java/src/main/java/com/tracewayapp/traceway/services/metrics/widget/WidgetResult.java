package com.tracewayapp.traceway.services.metrics.widget;

import com.tracewayapp.traceway.models.telemetry.TimePoint;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The series of a widget source by their labels, or the problem to show instead.
 *
 * @param truncated whether there were more than 200 series
 * @param status the HTTP status of the problem, 0 without one
 * @param problem empty without one
 */
public record WidgetResult(Map<String, List<TimePoint>> series, boolean truncated, int status, String problem) {
    static WidgetResult problem(int status, String problem) {
        return new WidgetResult(new TreeMap<>(), false, status, problem);
    }

    public boolean failed() {
        return !problem.isEmpty();
    }
}
