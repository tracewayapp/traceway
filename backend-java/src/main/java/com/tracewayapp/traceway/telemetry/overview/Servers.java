package com.tracewayapp.traceway.telemetry.overview;

import com.tracewayapp.traceway.telemetry.read.MetricReads.Aggregation;
import com.tracewayapp.traceway.telemetry.read.MetricReads.ServerSample;
import com.tracewayapp.traceway.telemetry.read.MetricReads;
import com.tracewayapp.traceway.telemetry.read.TimePoint;
import com.tracewayapp.traceway.telemetry.read.Window;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The servers of a project and how loaded they are, from the host metrics of an OpenTelemetry collector, else from what the
 * SDKs report about their own process.
 */
final class Servers {
    static final Duration REPORTED_WITHIN = Duration.ofMinutes(30);

    private static final int INTERVAL_MINUTES = 2;
    private static final String CPU = "system.cpu.utilization";
    private static final String MEMORY = "system.memory.utilization";
    private static final String FILESYSTEM = "system.filesystem.utilization";
    private static final String NETWORK = "system.network.io";
    private static final String SERVER = "server_name";

    /** Percentages and rates are null when nothing reported them. */
    record Row(String serverName, UUID projectId, String projectName, Double cpuPct, Double memoryPct, Double diskPct,
               Double networkRxBps, Double networkTxBps, Instant lastReportedAt, List<TimePoint> trend, String telemetrySource,
               Integer dashboardId, String hostName, String hostId, String hostArch, String osType, String osDescription,
               String cloudProvider, String cloudRegion, String k8sClusterName, String k8sNodeName) {}

    /** @param trend the CPU usage over time */
    private record Usage(List<TimePoint> trend, Double cpu, Double memory, Double disk, Double received, Double sent) {
        static final Usage UNKNOWN = new Usage(List.of(), null, null, null, null, null);

        /** Fills what the collector left out from what the SDK reports. */
        Usage orElse(Usage sdk) {
            return new Usage(cpu == null ? sdk.trend : trend, cpu == null ? sdk.cpu : cpu, memory == null ? sdk.memory : memory,
                    disk, received, sent);
        }
    }

    private final MetricReads metrics;
    private final OverviewProject project;
    private final Window window;

    private Servers(MetricReads metricReads, OverviewProject project, Instant now) {
        this.metrics = metricReads;
        this.project = project;
        this.window = new Window(project.id(), now.minus(REPORTED_WITHIN), now);
    }

    /** @param dashboardId the host dashboard the project shows, or null */
    static List<Row> of(MetricReads metricReads, OverviewProject project, Integer dashboardId, Instant now) {
        return new Servers(metricReads, project, now).rows(dashboardId);
    }

    private List<Row> rows(Integer dashboardId) {
        Map<String, ServerSample> collected = latest(CPU);
        Map<String, ServerSample> reported = latest(MetricReads.CPU_USAGE);
        Map<String, Usage> fromCollector = collected.isEmpty() ? Map.of() : collectorUsage(collected.keySet());
        Map<String, Usage> fromSdk = reported.isEmpty() ? Map.of() : sdkUsage(reported.keySet());
        Map<String, ServerSample> servers = new LinkedHashMap<>(collected);
        reported.forEach((name, sample) -> servers.merge(name, sample, Servers::latestOf));
        return servers.values().stream().map(server -> {
            String name = server.serverName();
            boolean hasCollector = collected.containsKey(name);
            Usage usage = fromCollector.getOrDefault(name, Usage.UNKNOWN);
            if (fromSdk.containsKey(name)) {
                usage = usage.orElse(fromSdk.get(name));
            }
            return row(server, hasCollector ? "otel" : "sdk", dashboardId, usage);
        }).toList();
    }

    private Map<String, ServerSample> latest(String metric) {
        Map<String, ServerSample> samples = new LinkedHashMap<>();
        metrics.latestPerServer(project.id(), metric, window.from()).forEach(sample -> samples.put(sample.serverName(), sample));
        return samples;
    }

    /** The first one describes the server; the later of the two times counts. */
    private static ServerSample latestOf(ServerSample first, ServerSample second) {
        return second.reportedAt().isAfter(first.reportedAt())
                ? new ServerSample(first.serverName(), first.value(), second.reportedAt(), first.tags()) : first;
    }

    private Row row(ServerSample server, String source, Integer dashboardId, Usage usage) {
        Map<String, String> tags = server.tags() == null ? Map.of() : server.tags();
        return new Row(server.serverName(), project.id(), project.name(), usage.cpu, usage.memory, usage.disk, usage.received,
                usage.sent, server.reportedAt(), usage.trend, source, dashboardId, tags.getOrDefault("host.name", ""),
                tags.getOrDefault("host.id", ""), tags.getOrDefault("host.arch", ""), tags.getOrDefault("os.type", ""),
                tags.getOrDefault("os.description", ""), tags.getOrDefault("cloud.provider", ""),
                tags.getOrDefault("cloud.region", ""), tags.getOrDefault("k8s.cluster.name", ""),
                tags.getOrDefault("k8s.node.name", ""));
    }

    private Map<String, Usage> collectorUsage(Iterable<String> servers) {
        Map<List<String>, List<TimePoint>> idle = series(CPU, Aggregation.AVERAGE, Map.of("state", "idle"));
        Map<List<String>, List<TimePoint>> memory = series(MEMORY, Aggregation.AVERAGE, Map.of("state", "used"));
        // Read-only mounts, such as the images snaps run from, always read as full, so a host's disk is its busiest writable
        // mount, and only without one the busiest of any mode.
        Map<List<String>, List<TimePoint>> disk = series(FILESYSTEM, Aggregation.LARGEST, Map.of("mode", "rw"));
        Map<List<String>, List<TimePoint>> anyDisk = null;
        Map<String, Double> received = networkRates("receive");
        Map<String, Double> sent = networkRates("transmit");
        Map<String, Usage> usage = new HashMap<>();
        for (String server : servers) {
            List<String> key = List.of(server);
            Double diskUsed = last(disk.get(key));
            if (diskUsed == null) {
                anyDisk = anyDisk == null ? series(FILESYSTEM, Aggregation.LARGEST, Map.of()) : anyDisk;
                diskUsed = last(anyDisk.get(key));
            }
            List<TimePoint> cpu = idle.getOrDefault(key, List.of()).stream()
                    .map(point -> new TimePoint(point.timestamp(), clamp(100 - percent(point.value())))).toList();
            usage.put(server, new Usage(cpu, last(cpu), percentOrNull(last(memory.get(key))), percentOrNull(diskUsed),
                    received.get(server), sent.get(server)));
        }
        return usage;
    }

    private Map<List<String>, List<TimePoint>> series(String metric, Aggregation aggregation, Map<String, String> tags) {
        return metrics.series(new MetricReads.Series(window, metric, INTERVAL_MINUTES, aggregation, tags, List.of(SERVER)));
    }

    /**
     * Bytes per second by server. The metric is a counter per device, so samples may not be added up inside a minute or across
     * devices: the last of each minute is differenced per device, and the rates are added up. The running minute is left out.
     */
    private Map<String, Double> networkRates(String direction) {
        Window minutes = new Window(project.id(), window.from(), window.to().truncatedTo(ChronoUnit.MINUTES).minusMillis(1));
        Map<String, Double> rates = new HashMap<>();
        metrics.series(new MetricReads.Series(minutes, NETWORK, 1, Aggregation.LAST, Map.of("direction", direction),
                List.of("device", SERVER))).forEach((key, points) -> {
                    Double rate = counterRate(points);
                    if (rate != null) {
                        rates.merge(key.getLast(), rate, Double::sum);
                    }
                });
        return rates;
    }

    /** Between the last two points; 0 when the counter started over, null when there is nothing to compare. */
    static Double counterRate(List<TimePoint> points) {
        if (points.size() < 2) {
            return null;
        }
        TimePoint latest = points.getLast();
        TimePoint previous = points.get(points.size() - 2);
        double seconds = Duration.between(previous.timestamp(), latest.timestamp()).toNanos() / 1e9;
        return seconds <= 0 ? null : Math.max(0, latest.value() - previous.value()) / seconds;
    }

    private Map<String, Usage> sdkUsage(Collection<String> servers) {
        Map<String, List<TimePoint>> cpu = averages(MetricReads.CPU_USAGE, servers);
        Map<String, List<TimePoint>> used = averages(MetricReads.MEMORY_USAGE, servers);
        Map<String, List<TimePoint>> total = averages(MetricReads.MEMORY_TOTAL, servers);
        Map<String, Usage> usage = new HashMap<>();
        for (String server : servers) {
            Double cpuUsed = last(cpu.get(server));
            Double memoryUsed = last(used.get(server));
            Double memoryTotal = last(total.get(server));
            usage.put(server, new Usage(cpu.get(server), cpuUsed == null ? null : clamp(cpuUsed),
                    memoryUsed == null || memoryTotal == null || memoryTotal <= 0 ? null : clamp(memoryUsed / memoryTotal * 100),
                    null, null, null));
        }
        return usage;
    }

    private Map<String, List<TimePoint>> averages(String metric, Collection<String> servers) {
        return metrics.averagePerServer(window, metric, INTERVAL_MINUTES, servers);
    }

    private static Double last(List<TimePoint> points) {
        return points == null || points.isEmpty() ? null : points.getLast().value();
    }

    private static Double percentOrNull(Double value) {
        return value == null ? null : percent(value);
    }

    /** The collector reports a fraction; a value above 1 is taken for a percentage already. */
    static double percent(double value) {
        return clamp(value <= 1 ? value * 100 : value);
    }

    private static double clamp(double percent) {
        return Math.clamp(percent, 0, 100);
    }
}
