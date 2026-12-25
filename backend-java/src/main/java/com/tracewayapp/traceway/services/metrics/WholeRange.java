package com.tracewayapp.traceway.services.metrics;

import com.tracewayapp.traceway.models.telemetry.TimePoint;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.ToDoubleFunction;

/**
 * One value per series for a whole range. Buckets are aligned to the epoch, so even a range shorter than one bucket can be
 * split over two, whose values have to be put back together.
 */
final class WholeRange {
    private WholeRange() {}

    /** @param counts how many points each value of an average stands for */
    static Map<String, List<TimePoint>> merge(Map<String, List<TimePoint>> series, Map<String, List<TimePoint>> counts,
                                              String aggregation, Instant from, Instant to, int intervalMinutes) {
        Map<String, List<TimePoint>> merged = new TreeMap<>();
        series.forEach((key, points) -> merged.put(key, List.of(new TimePoint(from, switch (aggregation) {
            case "avg" -> average(points, counts.getOrDefault(key, List.of()));
            case "min" -> points.stream().mapToDouble(TimePoint::value).min().orElse(0);
            case "max" -> points.stream().mapToDouble(TimePoint::value).max().orElse(0);
            case "last" -> points.stream().max(Comparator.comparing(TimePoint::timestamp)).map(TimePoint::value).orElse(0.0);
            case "rate" -> sum(points, TimePoint::value)
                    * (intervalMinutes * 60.0 / Math.max(1, Duration.between(from, to).toNanos() / 1e9));
            default -> sum(points, TimePoint::value);
        }))));
        return merged;
    }

    private static double average(List<TimePoint> points, List<TimePoint> counts) {
        Map<Instant, Double> weights = new HashMap<>();
        counts.forEach(p -> weights.put(p.timestamp(), p.value()));
        ToDoubleFunction<TimePoint> weight = p -> weights.getOrDefault(p.timestamp(), 0.0);
        double total = sum(points, weight);
        double sum = sum(points, p -> p.value() * weight.applyAsDouble(p));
        return total > 0 ? sum / total : sum;
    }

    /** Plain addition in order: a compensated stream sum would differ in the last digit. */
    private static double sum(List<TimePoint> points, ToDoubleFunction<TimePoint> value) {
        double sum = 0;
        for (TimePoint p : points) {
            sum += value.applyAsDouble(p);
        }
        return sum;
    }
}
