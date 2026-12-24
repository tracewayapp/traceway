package com.tracewayapp.traceway.queries.promquery;

import java.time.Instant;
import java.util.List;
import java.util.Set;

/**
 * Asks for every series of the named point metrics inside a time range.
 *
 * @param counters the metrics whose bucket sample is its largest value (a counter only grows, so that is its last);
 *     every other metric gets {@code pick}
 * @param maxSamples how many samples may be read, 0 for any number; past it the read throws {@link TooManySamples}
 * @param seriesOnly returns each series once and without samples. {@code maxSamples} then bounds the series: one more is
 *     returned and nothing thrown, so that the caller can say the answer was cut short
 */
public record PointRead(
    List<String> names, Instant from, Instant to, Resolution resolution, List<TagFilter> filters, Set<String> counters,
    Pick pick, int maxSamples, boolean seriesOnly
) {
    /** The value a bucket of a gauge stands for. */
    public enum Pick { AVERAGE, MIN, MAX }

    /** A raw point has the same value in all three. */
    public double value(String name, double average, double min, double max) {
        if (pick == Pick.MIN) {
            return min;
        }
        return pick == Pick.MAX || counters.contains(name) ? max : average;
    }

    /**
     * Keeps the series that have a tag of this value whose key matches {@code key}, where an underscore stands for any one
     * character: a PromQL label written {@code host_name} finds the tag {@code host.name}, and the caller looks at the
     * exact key again. The value is never empty, as a missing tag equals {@code ""} in PromQL.
     */
    public record TagFilter(String key, String value) {
        /** Whether the key can only match itself. */
        public boolean isExact() {
            return key.indexOf('_') < 0;
        }

        /** The key as a pattern for {@link com.tracewayapp.traceway.db.Like#ESCAPE}. */
        public String like() {
            return key.replace("!", "!!").replace("%", "!%");
        }

        /** The key as a pattern of SQLite's GLOB, which unlike its LIKE is case-sensitive. */
        public String glob() {
            StringBuilder out = new StringBuilder();
            for (char c : key.toCharArray()) {
                switch (c) {
                    case '*' -> out.append("[*]");
                    case '?' -> out.append("[?]");
                    case '[' -> out.append("[[]");
                    case '_' -> out.append('?');
                    default -> out.append(c);
                }
            }
            return out.toString();
        }
    }

    /** The read holds more samples than it may. */
    public static final class TooManySamples extends RuntimeException {
        public TooManySamples() {
            super("too many samples", null, false, false);
        }
    }
}
