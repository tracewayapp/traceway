package com.tracewayapp.traceway.metrics;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.Failed;
import com.tracewayapp.traceway.http.Refusal;
import com.tracewayapp.traceway.metrics.DashboardMetrics.Tile;
import com.tracewayapp.traceway.telemetry.read.EndpointReads;
import com.tracewayapp.traceway.telemetry.read.ExceptionReads;
import com.tracewayapp.traceway.telemetry.read.MetricReads;
import com.tracewayapp.traceway.telemetry.read.TimePoint;
import com.tracewayapp.traceway.telemetry.read.Window;
import com.tracewayapp.traceway.util.Uuids;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.DoubleSupplier;
import java.util.function.Supplier;

/** The fixed sets of tiles for an application, its traffic and its servers. */
public final class MetricsController {
    private static final double NANOS_PER_MILLI = 1_000_000;

    private MetricsController() {}

    record ServerMetrics(List<Tile> metrics, List<String> availableServers, Instant lastUpdated) {}

    record StatsMetrics(List<Tile> metrics, Instant lastUpdated) {}

    /** The asked range and the one of the same length before it. */
    private record Periods(Window current, Window previous, int intervalMinutes, Instant now) {
        static Periods of(Ctx c) {
            UUID projectId = Uuids.parse(c.query("projectId"));
            if (projectId == null) {
                throw new Refusal(400, "Invalid project ID");
            }
            Instant now = Instant.now();
            Instant from = MetricDiscoveryController.time(c.query("fromDate"), now.minus(Duration.ofHours(24)));
            Instant to = MetricDiscoveryController.time(c.query("toDate"), now);
            Duration length = Duration.between(from, to);
            return new Periods(new Window(projectId, from, to), new Window(projectId, from.minus(length), from),
                    ChartIntervals.minutesFor(length), now);
        }

        /** @param step what the error of a failed read names */
        Tile perServer(String step, String id, String title, String unit, String metric, double divisor, String kind) {
            MetricReads reads = MetricReads.get();
            Map<String, List<TimePoint>> servers = new TreeMap<>();
            loading(step, () -> reads.averagePerServer(current, metric, intervalMinutes, List.of())).forEach((server, points) ->
                    servers.put(server, points.stream().map(p -> new TimePoint(p.timestamp(), p.value() / divisor)).toList()));
            return DashboardMetrics.perServer(id, title, unit, servers,
                    orZero(() -> reads.average(previous, metric)) / divisor, kind);
        }

        List<String> servers() {
            try {
                return MetricReads.get().servers(current);
            } catch (RuntimeException e) {
                Log.localError("failed to list the servers of project " + current.projectId(), e);
                return List.of();
            }
        }
    }

    private static <T> T loading(String step, Supplier<T> read) {
        try {
            return read.get();
        } catch (RuntimeException e) {
            throw Failed.at("error loading " + step, e);
        }
    }

    /** What is only compared with must not fail the page. */
    private static double orZero(DoubleSupplier read) {
        try {
            return read.getAsDouble();
        } catch (RuntimeException e) {
            Log.localError("failed to read the previous period of a metric", e);
            return 0;
        }
    }

    public static void application(Ctx c) {
        Periods p = Periods.of(c);
        List<String> servers = p.servers();
        c.json(200, new ServerMetrics(List.of(
                p.perServer("goRoutinesPerServer", "go_routines", "Go Routines", "", "go.go_routines", 1, "go_routines"),
                p.perServer("heapObjectsPerServer", "heap_objects", "Heap Objects", "", "go.heap_objects", 1, "heap_objects"),
                p.perServer("numGCPerServer", "num_gc", "GC Cycles", "", "go.num_gc", 1, "num_gc"),
                p.perServer("gcPausePerServer", "gc_pause", "GC Pause", "ms", "go.gc_pause", NANOS_PER_MILLI, "gc_pause")), servers, p.now));
    }

    public static void server(Ctx c) {
        Periods p = Periods.of(c);
        List<String> servers = p.servers();
        c.json(200, new ServerMetrics(List.of(
                p.perServer("cpuPerServer", "cpu_usage", "CPU Usage", "%", "cpu.used_pcnt", 1, "cpu"),
                p.perServer("memPerServer", "memory_usage", "Memory Usage", "MB", "mem.used", 1, "memory"),
                p.perServer("memTotalPerServer", "memory_total", "Total Memory", "MB", "mem.total", 1, "memory_total")), servers, p.now));
    }

    /** Traffic is not split by server. */
    public static void stats(Ctx c) {
        Periods p = Periods.of(c);
        EndpointReads endpoints = EndpointReads.get();
        ExceptionReads exceptions = ExceptionReads.get();
        List<TimePoint> requests = loading("requestsTrend", () -> endpoints.countOverTime(p.current, p.intervalMinutes));
        List<TimePoint> thrown = loading("exceptionsTrend", () -> exceptions.countOverTime(p.current, p.intervalMinutes));
        List<TimePoint> durations = loading("avgDurationTrend",
                () -> endpoints.averageDurationOverTime(p.current, p.intervalMinutes));
        List<TimePoint> errorRates = loading("errorRateTrend", () -> endpoints.errorRateOverTime(p.current, p.intervalMinutes));
        c.json(200, new StatsMetrics(List.of(
                DashboardMetrics.tile("requests", "Requests", orZero(() -> endpoints.count(p.current)), "count",
                        requests, orZero(() -> endpoints.count(p.previous)), "requests"),
                DashboardMetrics.tile("exceptions", "Exceptions", orZero(() -> exceptions.count(p.current)), "count",
                        thrown, orZero(() -> exceptions.count(p.previous)),
                        "exceptions"),
                DashboardMetrics.tile("avg_response_time", "Avg Response Time", DashboardMetrics.last(durations), "ms", durations,
                        orZero(() -> DashboardMetrics.mean(endpoints.averageDurationOverTime(p.previous, p.intervalMinutes))),
                        "response_time"),
                DashboardMetrics.tile("error_rate", "Error Rate", DashboardMetrics.last(errorRates), "%", errorRates,
                        orZero(() -> DashboardMetrics.mean(endpoints.errorRateOverTime(p.previous, p.intervalMinutes))),
                        "error_rate")), p.now));
    }
}
