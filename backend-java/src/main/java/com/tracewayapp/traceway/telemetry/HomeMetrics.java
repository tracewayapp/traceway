package com.tracewayapp.traceway.telemetry;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.telemetry.HomeMetric.Kind;
import com.tracewayapp.traceway.telemetry.read.EndpointReads;
import com.tracewayapp.traceway.telemetry.read.ExceptionReads;
import com.tracewayapp.traceway.telemetry.read.MetricReads;
import com.tracewayapp.traceway.telemetry.read.TelemetryReadException;
import com.tracewayapp.traceway.telemetry.read.TimePoint;
import com.tracewayapp.traceway.telemetry.read.Window;
import java.time.Duration;
import java.util.List;
import java.util.TreeMap;
import java.util.function.DoubleSupplier;
import java.util.stream.Stream;

/** Reads the charts of the home page for a range, each compared with the range of the same length before it. */
final class HomeMetrics {
    private static final double NANOS_PER_MILLI = 1_000_000;

    private final Window range;
    private final Window before;
    private final int interval;
    private final List<String> servers;

    /** @param servers the only servers to show, all of them when empty */
    HomeMetrics(Window range, List<String> servers) {
        Duration length = Duration.between(range.from(), range.to());
        this.range = range;
        this.before = new Window(range.projectId(), range.from().minus(length), range.from());
        this.interval = interval(length);
        this.servers = servers;
    }

    private static int interval(Duration length) {
        if (length.compareTo(Duration.ofHours(2)) < 0) {
            return 1;
        }
        if (length.compareTo(Duration.ofHours(12)) < 0) {
            return 5;
        }
        if (length.compareTo(Duration.ofHours(48)) < 0) {
            return 15;
        }
        return length.compareTo(Duration.ofDays(7)) < 0 ? 60 : 240;
    }

    Stream<HomeMetric> ofRequests() {
        EndpointReads endpoints = EndpointReads.get();
        ExceptionReads exceptions = ExceptionReads.get();
        List<TimePoint> durations = endpoints.averageDurationOverTime(range, interval);
        List<TimePoint> errors = endpoints.errorRateOverTime(range, interval);
        return Stream.of(
                HomeMetric.of(Kind.REQUESTS, endpoints.countOverTime(range, interval), orZero(() -> endpoints.count(range)),
                        orZero(() -> endpoints.count(before))),
                HomeMetric.of(Kind.EXCEPTIONS, exceptions.countOverTime(range, interval), orZero(() -> exceptions.count(range)),
                        orZero(() -> exceptions.count(before))),
                HomeMetric.of(Kind.RESPONSE_TIME, durations, last(durations),
                        orZero(() -> average(endpoints.averageDurationOverTime(before, interval)))),
                HomeMetric.of(Kind.ERROR_RATE, errors, last(errors),
                        orZero(() -> average(endpoints.errorRateOverTime(before, interval)))));
    }

    Stream<HomeMetric> ofServers() {
        return Stream.of(ofServers(Kind.CPU, MetricReads.CPU_USAGE, 1), ofServers(Kind.MEMORY, MetricReads.MEMORY_USAGE, 1),
                ofServers(Kind.MEMORY_TOTAL, MetricReads.MEMORY_TOTAL, 1), ofServers(Kind.GO_ROUTINES, "go.go_routines", 1),
                ofServers(Kind.HEAP_OBJECTS, "go.heap_objects", 1), ofServers(Kind.GC_CYCLES, "go.num_gc", 1),
                ofServers(Kind.GC_PAUSE, "go.gc_pause", NANOS_PER_MILLI));
    }

    private HomeMetric ofServers(Kind kind, String metric, double divisor) {
        TreeMap<String, List<TimePoint>> perServer = new TreeMap<>(MetricReads.get().averagePerServer(range, metric, interval, servers));
        perServer.replaceAll((server, points) -> points.stream()
                .map(point -> new TimePoint(point.timestamp(), point.value() / divisor)).toList());
        return HomeMetric.ofServers(kind, perServer, orZero(() -> MetricReads.get().average(before, metric)) / divisor);
    }

    /** The servers that reported in the range, for the filter. */
    List<String> servers() {
        try {
            return MetricReads.get().servers(range);
        } catch (TelemetryReadException e) {
            Log.error("failed to list the servers of project " + range.projectId(), e);
            return List.of();
        }
    }

    /** The page shows its charts even when a comparison cannot be read. */
    private static double orZero(DoubleSupplier read) {
        try {
            return read.getAsDouble();
        } catch (TelemetryReadException e) {
            Log.error("failed to read a comparison of the home page", e);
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
