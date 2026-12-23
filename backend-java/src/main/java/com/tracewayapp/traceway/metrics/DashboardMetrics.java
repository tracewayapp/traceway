package com.tracewayapp.traceway.metrics;

import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.telemetry.read.TimePoint;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** The tiles of the metric pages: a value, its trend, the change from the period before and a health status. */
public final class DashboardMetrics {
    public record ServerTrend(String serverName, double value, List<TimePoint> trend) {}

    /** @param trend null when no server reported */
    public record Tile(String id, String name, double value, String unit, List<TimePoint> trend,
                       @OmitEmpty List<ServerTrend> servers, double change24h, String status) {}

    private DashboardMetrics() {}

    /** @param kind selects the thresholds of the status */
    public static Tile tile(String id, String name, double value, String unit, List<TimePoint> trend, double previous,
                            String kind) {
        return new Tile(id, titled(name, unit), value, unit, trend, List.of(), change(value, previous), status(value, kind));
    }

    /** The value is the average of the servers' last values, the trend their average at each time. */
    public static Tile perServer(String id, String name, String unit, Map<String, List<TimePoint>> servers, double previous,
                                 String kind) {
        List<ServerTrend> trends = new ArrayList<>();
        TreeMap<Instant, List<Double>> byTime = new TreeMap<>();
        new TreeMap<>(servers).forEach((server, trend) -> {
            trends.add(new ServerTrend(server, last(trend), trend));
            trend.forEach(p -> byTime.computeIfAbsent(p.timestamp(), t -> new ArrayList<>()).add(p.value()));
        });
        double value = average(trends.stream().map(ServerTrend::value).toList());
        List<TimePoint> trend = byTime.isEmpty() ? null
                : byTime.entrySet().stream().map(e -> new TimePoint(e.getKey(), average(e.getValue()))).toList();
        return new Tile(id, titled(name, unit), value, unit, trend, trends, change(value, previous), status(value, kind));
    }

    private static String titled(String name, String unit) {
        return unit.isEmpty() || unit.equals("count") ? name : name + " (" + unit + ")";
    }

    private static double change(double value, double previous) {
        return previous > 0 ? (value - previous) / previous * 100 : 0;
    }

    public static double last(List<TimePoint> points) {
        return points.isEmpty() ? 0 : points.getLast().value();
    }

    public static double mean(List<TimePoint> points) {
        return average(points.stream().map(TimePoint::value).toList());
    }

    private static double average(List<Double> values) {
        double sum = 0;
        for (double v : values) {
            sum += v;
        }
        return values.isEmpty() ? 0 : sum / values.size();
    }

    static String status(double value, String kind) {
        return switch (kind) {
            // Little traffic may be a problem.
            case "requests" -> value < 10 ? "critical" : value < 100 ? "warning" : "healthy";
            case "exceptions" -> above(value, 10, 50);
            case "response_time" -> above(value, 200, 500);
            case "error_rate" -> above(value, 2, 5);
            case "cpu" -> above(value, 70, 90);
            case "memory" -> above(value, 700, 900);
            case "go_routines" -> above(value, 5000, 10_000);
            case "heap_objects" -> above(value, 500_000, 1_000_000);
            default -> "healthy";
        };
    }

    private static String above(double value, double warning, double critical) {
        return value > critical ? "critical" : value > warning ? "warning" : "healthy";
    }
}
