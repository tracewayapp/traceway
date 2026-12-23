package com.tracewayapp.traceway.alerting;

import com.tracewayapp.traceway.clientmetrics.Metric;
import com.tracewayapp.traceway.clientmetrics.MetricCatalog;
import com.tracewayapp.traceway.telemetry.histogram.Histogram;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/** {@code metric_histogram.go}: a {@code metric_threshold} rule over a metric stored as a distribution. */
final class HistogramSeries {
    private HistogramSeries() {}

    /** Clients upload when their page is hidden or every few minutes, so the last minutes are still filling. */
    static final Duration LAG = Duration.ofMinutes(2);
    /** The p95 of three page views is not a p95. */
    private static final int DEFAULT_MIN_COUNT = 10;
    static final Map<String, Double> QUANTILES = Map.of("p50", 0.5, "p75", 0.75, "p90", 0.9, "p95", 0.95, "p99", 0.99);

    /** The merged observations of one group, by the start of their time bucket. */
    static final class Group {
        final TreeMap<Instant, Histogram> buckets = new TreeMap<>();
        private double count;
    }

    /**
     * Merges histogram rows into one histogram per group and time bucket, in any order. Past the group cap the groups with
     * the most observations stay; past a multiple of it further groups are not looked at.
     */
    static final class Collector {
        private final long bucketSeconds;
        private final List<String> groupBy;
        private Map<String, Group> groups = new HashMap<>();
        private boolean truncated;

        Collector(int intervalMinutes, List<String> groupBy) {
            this.bucketSeconds = 60L * Math.max(1, intervalMinutes);
            this.groupBy = groupBy;
        }

        void add(Instant recordedAt, Map<String, String> dims, Histogram histogram) {
            String key = key(dims);
            Group group = groups.get(key);
            if (group == null) {
                if (groups.size() >= Math.max(2 * MetricSeries.MAX_SCANNED, MetricSeries.MAX_SCANNED + 2000)) {
                    truncated = true;
                    return;
                }
                groups.put(key, group = new Group());
            }
            Instant bucket = Instant.ofEpochSecond(recordedAt.getEpochSecond() / bucketSeconds * bucketSeconds);
            group.buckets.computeIfAbsent(bucket, b -> new Histogram()).merge(histogram);
            group.count += histogram.count();
        }

        private String key(Map<String, String> dims) {
            if (groupBy.isEmpty()) {
                return "__all__";
            }
            String key = String.join(MetricSeries.KEY_SEPARATOR, groupBy.stream().map(k -> dims.getOrDefault(k, "")).toList());
            return key.isEmpty() ? "(empty)" : key;
        }

        Read result() {
            if (groups.size() > MetricSeries.MAX_SCANNED) {
                truncated = true;
                Map<String, Group> kept = new HashMap<>();
                groups.entrySet().stream()
                        .sorted(Comparator.comparingDouble((Map.Entry<String, Group> e) -> -e.getValue().count)
                                .thenComparing(Map.Entry::getKey))
                        .limit(MetricSeries.MAX_SCANNED).forEach(e -> kept.put(e.getKey(), e.getValue()));
                groups = kept;
            }
            return new Read(groups, truncated);
        }
    }

    record Read(Map<String, Group> groups, boolean truncated) {}

    /** Null when the metric is not stored as a distribution; its points are read then. */
    static MetricSeries.Scan scan(MetricSeries.Config cfg, UUID projectId, Instant now) {
        if (cfg.aggregation().equals("last")) {
            return null;
        }
        Instant to = now.minus(LAG);
        Instant from = to.minus(Duration.ofMinutes(cfg.lookbackMinutes()));
        Read read = AlertReads.get().histograms(new AlertReads.Window(projectId, from, to), cfg.metricName(),
                cfg.lookbackMinutes() + 1, cfg.tags(), cfg.groupBy());
        Map<String, Histogram> merged = new TreeMap<>();
        read.groups.forEach((key, group) -> {
            Histogram h = merge(group.buckets.values());
            if (h.count() > 0) {
                merged.put(key, h);
            }
        });
        // Without rows this is a distribution nobody sent, which has nothing to evaluate, or a point metric. good_ratio
        // exists for distributions only.
        if (merged.isEmpty() && !cfg.aggregation().equals("good_ratio") && !isDistribution(cfg.metricName())) {
            return null;
        }
        List<MetricSeries.Series> series = new ArrayList<>();
        merged.forEach((key, h) -> {
            Double value = value(h, cfg);
            series.add(new MetricSeries.Series(cfg.groupBy().isEmpty() ? "" : key, value == null ? 0 : value, value == null, ""));
        });
        return new MetricSeries.Scan(series, read.truncated);
    }

    static Histogram merge(Iterable<Histogram> parts) {
        Histogram h = new Histogram();
        parts.forEach(h::merge);
        return h;
    }

    private static boolean isDistribution(String name) {
        Metric metric = MetricCatalog.find(name);
        return metric != null && metric.shape() == Metric.Shape.DISTRIBUTION;
    }

    /** The number a rule compares, or null when too little was observed. {@code good_ratio} is a percentage here. */
    static Double value(Histogram h, MetricSeries.Config cfg) {
        switch (cfg.aggregation()) {
            case "count", "sum" -> {
                return aggregate(h, cfg.aggregation());
            }
            case "max", "min" -> {
                // An extreme was observed, it is not an estimate: one frozen page is a frozen page.
                if (cfg.minCount() <= 0) {
                    return aggregate(h, cfg.aggregation());
                }
            }
            default -> { }
        }
        if (h.effectiveCount() < (cfg.minCount() <= 0 ? DEFAULT_MIN_COUNT : cfg.minCount())) {
            return null;
        }
        if (cfg.aggregation().equals("good_ratio")) {
            double threshold = cfg.goodThreshold();
            if (threshold <= 0) {
                Metric metric = MetricCatalog.find(cfg.metricName());
                threshold = metric == null ? 0 : metric.good();
            }
            return threshold <= 0 ? null : (Double) (h.count() <= 0 ? 0 : 100 * (h.countAtOrBelow(threshold) / h.count()));
        }
        return aggregate(h, cfg.aggregation());
    }

    static double aggregate(Histogram h, String aggregation) {
        if (h.count() <= 0) {
            return 0;
        }
        Double q = QUANTILES.get(aggregation);
        if (q != null) {
            return h.quantile(q);
        }
        return switch (aggregation) {
            case "min" -> h.min();
            case "max" -> h.max();
            case "sum" -> h.sum();
            case "count" -> h.count();
            default -> h.sum() / h.count();
        };
    }
}
