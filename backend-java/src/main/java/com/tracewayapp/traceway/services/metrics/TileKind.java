package com.tracewayapp.traceway.services.metrics;

import com.tracewayapp.traceway.dto.metrics.Tile;
import com.tracewayapp.traceway.dto.metrics.TileServer;
import com.tracewayapp.traceway.models.telemetry.TimePoint;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import org.jspecify.annotations.Nullable;

/** What a tile is about. A value past a limit is a warning or critical; for requests, one that falls short of it. */
enum TileKind {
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
    private final String label;
    private final String unit;
    private final double warning;
    private final double critical;

    TileKind(String id, String label, String unit) {
        this(id, label, unit, Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY);
    }

    TileKind(String id, String label, String unit, double warning, double critical) {
        this.id = id;
        this.label = label;
        this.unit = unit;
        this.warning = warning;
        this.critical = critical;
    }

    /** What the span of its reads is called. */
    String spanName() {
        return "loading " + label.toLowerCase(Locale.ROOT);
    }

    private String title() {
        return unit.isEmpty() || unit.equals("count") ? label : label + " (" + unit + ")";
    }

    private String status(double value) {
        if (this == REQUESTS ? value < critical : value > critical) {
            return "critical";
        }
        return (this == REQUESTS ? value < warning : value > warning) ? "warning" : "healthy";
    }

    Tile tile(@Nullable List<TimePoint> trend, double current, double previous) {
        return tile(trend == null ? List.of() : trend, null, current, previous);
    }

    private Tile tile(@Nullable List<TimePoint> trend, @Nullable List<TileServer> servers, double current, double previous) {
        return new Tile(id, title(), current, unit, trend, servers,
                previous > 0 ? (current - previous) / previous * 100 : 0, status(current));
    }

    /** The average of the servers, at each moment and of what each reported last. */
    Tile tile(SortedMap<String, List<TimePoint>> perServer, double previous) {
        List<TileServer> servers = new ArrayList<>();
        SortedMap<Instant, List<Double>> moments = new TreeMap<>();
        for (Map.Entry<String, List<TimePoint>> server : perServer.entrySet()) {
            List<TimePoint> points = server.getValue();
            servers.add(new TileServer(server.getKey(), points.isEmpty() ? 0 : points.getLast().value(), points));
            points.forEach(point -> moments.computeIfAbsent(point.timestamp(), _ -> new ArrayList<>()).add(point.value()));
        }
        List<TimePoint> trend = moments.entrySet().stream()
                .map(moment -> new TimePoint(moment.getKey(), average(moment.getValue()))).toList();
        return tile(trend.isEmpty() ? null : trend, servers, average(servers.stream().map(TileServer::value).toList()), previous);
    }

    /** Added in order: the compensated sum of a stream differs in the last digit. */
    private static double average(List<Double> values) {
        double sum = 0;
        for (double value : values) {
            sum += value;
        }
        return values.isEmpty() ? 0 : sum / values.size();
    }
}
