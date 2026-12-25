package com.tracewayapp.traceway.services.metrics;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.dto.metrics.Tile;
import com.tracewayapp.traceway.models.telemetry.TimePoint;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.repositories.telemetry.EndpointReads;
import com.tracewayapp.traceway.repositories.telemetry.ExceptionReads;
import com.tracewayapp.traceway.repositories.telemetry.MetricReads;
import java.time.Duration;
import java.util.List;
import java.util.TreeMap;
import java.util.function.DoubleSupplier;
import java.util.function.Function;
import java.util.function.ToDoubleFunction;

/** Reads the tiles of a range, each compared with the range of the same length before it. */
public final class Tiles {
    private static final double NANOS_PER_MILLI = 1_000_000;

    private final EndpointReads endpointReads;
    private final ExceptionReads exceptionReads;
    private final MetricReads metricReads;
    private final Window range;
    private final Window before;
    private final int interval;
    private final List<String> only;

    /** @param servers the only servers to show, all of them when empty */
    public Tiles(EndpointReads endpointReads, ExceptionReads exceptionReads, MetricReads metricReads, Window range,
            List<String> servers) {
        this.endpointReads = endpointReads;
        this.exceptionReads = exceptionReads;
        this.metricReads = metricReads;
        Duration length = Duration.between(range.from(), range.to());
        this.range = range;
        this.before = new Window(range.projectId(), range.from().minus(length), range.from());
        this.interval = ChartIntervals.minutesFor(length);
        this.only = servers;
    }

    /** Traffic is not split by server. */
    public List<Tile> ofRequests() {
        return List.of(
                counted(TileKind.REQUESTS, window -> endpointReads.countOverTime(window, interval), endpointReads::count),
                counted(TileKind.EXCEPTIONS, window -> exceptionReads.countOverTime(window, interval), exceptionReads::count),
                lastOf(TileKind.RESPONSE_TIME, window -> endpointReads.averageDurationOverTime(window, interval)),
                lastOf(TileKind.ERROR_RATE, window -> endpointReads.errorRateOverTime(window, interval)));
    }

    private Tile counted(TileKind kind, Function<Window, List<TimePoint>> trend, ToDoubleFunction<Window> count) {
        try (var _ = Monitoring.startSpan(kind.spanName() + " trend")) {
            return kind.tile(trend.apply(range), orZero(() -> count.applyAsDouble(range)),
                    orZero(() -> count.applyAsDouble(before)));
        }
    }

    private Tile lastOf(TileKind kind, Function<Window, List<TimePoint>> read) {
        try (var _ = Monitoring.startSpan(kind.spanName())) {
            List<TimePoint> trend = read.apply(range);
            return kind.tile(trend, last(trend), orZero(() -> average(read.apply(before))));
        }
    }

    public List<Tile> ofHosts() {
        return List.of(ofServers(TileKind.CPU, MetricReads.CPU_USAGE, 1),
                ofServers(TileKind.MEMORY, MetricReads.MEMORY_USAGE, 1),
                ofServers(TileKind.MEMORY_TOTAL, MetricReads.MEMORY_TOTAL, 1));
    }

    public List<Tile> ofGoRuntime() {
        return List.of(ofServers(TileKind.GO_ROUTINES, "go.go_routines", 1),
                ofServers(TileKind.HEAP_OBJECTS, "go.heap_objects", 1),
                ofServers(TileKind.GC_CYCLES, "go.num_gc", 1),
                ofServers(TileKind.GC_PAUSE, "go.gc_pause", NANOS_PER_MILLI));
    }

    private Tile ofServers(TileKind kind, String metric, double divisor) {
        try (var _ = Monitoring.startSpan(kind.spanName())) {
            TreeMap<String, List<TimePoint>> perServer =
                    new TreeMap<>(metricReads.averagePerServer(range, metric, interval, only));
            perServer.replaceAll((_, points) -> points.stream()
                    .map(point -> new TimePoint(point.timestamp(), point.value() / divisor)).toList());
            return kind.tile(perServer, orZero(() -> metricReads.average(before, metric)) / divisor);
        }
    }

    /** The servers that reported in the range, for the filter. */
    public List<String> servers() {
        try {
            return metricReads.servers(range);
        } catch (RuntimeException e) {
            Log.localError("failed to list the servers of project " + range.projectId(), e);
            return List.of();
        }
    }

    /** The page shows its charts even when a comparison cannot be read. */
    private static double orZero(DoubleSupplier read) {
        try {
            return read.getAsDouble();
        } catch (RuntimeException e) {
            Log.localError("failed to read a comparison of a metrics page", e);
            return 0;
        }
    }

    private static double last(List<TimePoint> points) {
        return points == null || points.isEmpty() ? 0 : points.getLast().value();
    }

    private static double average(List<TimePoint> points) {
        double sum = 0;
        for (TimePoint point : points == null ? List.<TimePoint>of() : points) {
            sum += point.value();
        }
        return sum == 0 ? 0 : sum / points.size();
    }
}
