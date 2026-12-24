package com.tracewayapp.traceway.metrics;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.http.Failed;
import com.tracewayapp.traceway.metrics.Tile.Kind;
import com.tracewayapp.traceway.telemetry.read.EndpointReads;
import com.tracewayapp.traceway.telemetry.read.ExceptionReads;
import com.tracewayapp.traceway.telemetry.read.MetricReads;
import com.tracewayapp.traceway.telemetry.read.TimePoint;
import com.tracewayapp.traceway.telemetry.read.Window;
import java.time.Duration;
import java.util.List;
import java.util.TreeMap;
import java.util.function.DoubleSupplier;
import java.util.function.Function;
import java.util.function.Supplier;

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
        EndpointReads endpoints = endpointReads;
        ExceptionReads exceptions = exceptionReads;
        return List.of(
                loading("requests trend", "requestsTrend", () -> Tile.of(Kind.REQUESTS, endpoints.countOverTime(range, interval),
                        orZero(() -> endpoints.count(range)), orZero(() -> endpoints.count(before)))),
                loading("exceptions trend", "exceptionsTrend", () -> Tile.of(Kind.EXCEPTIONS, exceptions.countOverTime(range, interval),
                        orZero(() -> exceptions.count(range)), orZero(() -> exceptions.count(before)))),
                lastOf(Kind.RESPONSE_TIME, "avgDurationTrend", window -> endpoints.averageDurationOverTime(window, interval)),
                lastOf(Kind.ERROR_RATE, "errorRateTrend", window -> endpoints.errorRateOverTime(window, interval)));
    }

    private Tile lastOf(Kind kind, String series, Function<Window, List<TimePoint>> read) {
        return loading(kind.what(), series, () -> {
            List<TimePoint> trend = read.apply(range);
            return Tile.of(kind, trend, last(trend), orZero(() -> average(read.apply(before))));
        });
    }

    public List<Tile> ofHosts() {
        return List.of(ofServers(Kind.CPU, "cpuPerServer", MetricReads.CPU_USAGE, 1), ofServers(Kind.MEMORY, "memPerServer", MetricReads.MEMORY_USAGE, 1),
                ofServers(Kind.MEMORY_TOTAL, "memTotalPerServer", MetricReads.MEMORY_TOTAL, 1));
    }

    public List<Tile> ofGoRuntime() {
        return List.of(ofServers(Kind.GO_ROUTINES, "goRoutinesPerServer", "go.go_routines", 1), ofServers(Kind.HEAP_OBJECTS, "heapObjectsPerServer", "go.heap_objects", 1),
                ofServers(Kind.GC_CYCLES, "numGCPerServer", "go.num_gc", 1), ofServers(Kind.GC_PAUSE, "gcPausePerServer", "go.gc_pause", NANOS_PER_MILLI));
    }

    private Tile ofServers(Kind kind, String series, String metric, double divisor) {
        return loading(kind.what(), series, () -> {
            TreeMap<String, List<TimePoint>> perServer =
                    new TreeMap<>(metricReads.averagePerServer(range, metric, interval, only));
            perServer.replaceAll((server, points) -> points.stream()
                    .map(point -> new TimePoint(point.timestamp(), point.value() / divisor)).toList());
            return Tile.ofServers(kind, perServer, orZero(() -> metricReads.average(before, metric)) / divisor);
        });
    }

    /** @param series what Go's error calls the read */
    private static Tile loading(String what, String series, Supplier<Tile> read) {
        return Failed.within("loading " + what, "error loading " + series, read);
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
