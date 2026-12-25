package com.tracewayapp.traceway.services.clientmetrics;

import java.util.List;
import java.util.Map;

/**
 * One entry of the catalog. A client cannot send a metric that is not in it or registered as one of the project's custom
 * metrics, and cannot attach a dimension that is not listed, so a public project token cannot create series.
 *
 * @param max clamps an observation: an LCP of three hours is a suspended tab, not a measurement
 * @param dims the metric's own dimensions with their closed value sets; an empty set accepts any value up to the
 *     project's cap for that dimension
 * @param good with {@code poor}, the thresholds of a rated distribution; zero when unrated
 * @param perUser the device counts it once a day: it describes a person, not a page, so it takes no page dimension
 * @param eventsPerCost how many events cost one place of an address's per-minute budget. Frames come at the display's
 *     rate, so a client pays for a second of them, not for each one
 */
public record Metric(String name, String unit, Shape shape, double max, Map<String, List<String>> dims, double good, double poor,
        boolean perUser, double eventsPerCost) {
    public enum Shape {
        /** A value per observation, stored as a histogram. */
        DISTRIBUTION,
        /** Counts events. A ratio is two counters, {@code <name>} and {@code <name>.total}. */
        COUNTER
    }

    static Metric distribution(String name, String unit, double max) {
        return new Metric(name, unit, Shape.DISTRIBUTION, max, Map.of(), 0, 0, false, 1);
    }

    static Metric counter(String name) {
        return new Metric(name, "", Shape.COUNTER, 0, Map.of(), 0, 0, false, 1);
    }

    Metric with(Map<String, List<String>> ownDims) {
        return new Metric(name, unit, shape, max, ownDims, good, poor, perUser, eventsPerCost);
    }

    Metric rated(double goodUpTo, double poorFrom) {
        return new Metric(name, unit, shape, max, dims, goodUpTo, poorFrom, perUser, eventsPerCost);
    }

    Metric oncePerUser() {
        return new Metric(name, unit, shape, max, dims, good, poor, true, eventsPerCost);
    }

    Metric perSecondOf(double events) {
        return new Metric(name, unit, shape, max, dims, good, poor, perUser, events);
    }
}
