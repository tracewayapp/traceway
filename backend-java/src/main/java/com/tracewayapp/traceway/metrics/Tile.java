package com.tracewayapp.traceway.metrics;

import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.telemetry.read.TimePoint;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;

/**
 * A chart of the home page or of a fixed metrics page, with its current value.
 *
 * @param trend     null when no server reported the metric
 * @param change24h the change against the range before, in percent; 0 when there is nothing to compare with
 */
public record Tile(String id, String name, double value, String unit, List<TimePoint> trend, @OmitEmpty List<Server> servers,
                  double change24h, String status) {

    public record Server(String serverName, double value, List<TimePoint> trend) {}

    /** A value past a limit is a warning or critical; for requests, one that falls short of it. */
    enum Kind {
        REQUESTS("requests", "Requests", "count", 100, 10),
        EXCEPTIONS("exceptions", "Exceptions", "count", 10, 50),
        RESPONSE_TIME("avg_response_time", "Avg Response Time", "ms", 200, 500),
        ERROR_RATE("error_rate", "Error Rate", "%", 2, 5),
        CPU("cpu_usage", "CPU Usage", "%", 70, 90),
        MEMORY("memory_usage", "Memory Usage", "MB", 700, 900),
        MEMORY_TOTAL("memory_total", "Total Memory", "MB"),
        GO_ROUTINES("go_routines", "Go Routines", "", 5000, 10_000),
        HEAP_OBJECTS("heap_objects", "Heap Objects", "", 500_000, 1_000_000),
        GC_CYCLES("num_gc", "GC Cycles", ""),
        GC_PAUSE("gc_pause", "GC Pause", "ms");

        private final String id;
        private final String name;
        private final String title;
        private final String unit;
        private final double warning;
        private final double critical;

        Kind(String id, String name, String unit) {
            this(id, name, unit, Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY);
        }

        Kind(String id, String name, String unit, double warning, double critical) {
            this.id = id;
            this.name = name;
            this.title = unit.isEmpty() || unit.equals("count") ? name : name + " (" + unit + ")";
            this.unit = unit;
            this.warning = warning;
            this.critical = critical;
        }

        /** As the spans of Go's handlers call it. */
        String what() {
            return name.toLowerCase(Locale.ROOT);
        }

        private String status(double value) {
            if (this == REQUESTS ? value < critical : value > critical) {
                return "critical";
            }
            return (this == REQUESTS ? value < warning : value > warning) ? "warning" : "healthy";
        }
    }

    static Tile of(Kind kind, List<TimePoint> trend, double current, double previous) {
        return of(kind, trend == null ? List.of() : trend, null, current, previous);
    }

    private static Tile of(Kind kind, List<TimePoint> trend, List<Server> servers, double current, double previous) {
        return new Tile(kind.id, kind.title, current, kind.unit, trend, servers,
                previous > 0 ? (current - previous) / previous * 100 : 0, kind.status(current));
    }

    /** The average of the servers, at each moment and of what each reported last. */
    static Tile ofServers(Kind kind, SortedMap<String, List<TimePoint>> perServer, double previous) {
        List<Server> servers = new ArrayList<>();
        SortedMap<Instant, List<Double>> moments = new TreeMap<>();
        for (Map.Entry<String, List<TimePoint>> server : perServer.entrySet()) {
            List<TimePoint> points = server.getValue();
            servers.add(new Server(server.getKey(), points.isEmpty() ? 0 : points.getLast().value(), points));
            points.forEach(point -> moments.computeIfAbsent(point.timestamp(), at -> new ArrayList<>()).add(point.value()));
        }
        List<TimePoint> trend = moments.entrySet().stream()
                .map(moment -> new TimePoint(moment.getKey(), average(moment.getValue()))).toList();
        return of(kind, trend.isEmpty() ? null : trend, servers, average(servers.stream().map(Server::value).toList()), previous);
    }

    /** Added in order, as Go does: a stream's compensated sum differs in the last digit. */
    private static double average(List<Double> values) {
        double sum = 0;
        for (double value : values) {
            sum += value;
        }
        return values.isEmpty() ? 0 : sum / values.size();
    }
}
