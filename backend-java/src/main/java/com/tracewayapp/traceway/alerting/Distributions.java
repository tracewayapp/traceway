package com.tracewayapp.traceway.alerting;

import com.tracewayapp.traceway.clientmetrics.Metric;
import com.tracewayapp.traceway.clientmetrics.MetricCatalog;
import com.tracewayapp.traceway.telemetry.histogram.Histogram;
import com.tracewayapp.traceway.telemetry.histogram.HistogramPoint;
import com.tracewayapp.traceway.telemetry.histogram.HistogramSeries;
import com.tracewayapp.traceway.telemetry.read.HistogramReads;
import com.tracewayapp.traceway.telemetry.read.Window;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/** {@code metric_histogram.go}: a {@code metric_threshold} rule over a metric stored as a distribution. */
@Singleton
final class Distributions {
    /** Clients upload when their page is hidden or every few minutes, so the last minutes are still filling. */
    static final Duration LAG = Duration.ofMinutes(2);
    /** The p95 of three page views is not a p95. */
    private static final int DEFAULT_MIN_COUNT = 10;
    static final Map<String, Double> QUANTILES = Map.of("p50", 0.5, "p75", 0.75, "p90", 0.9, "p95", 0.95, "p99", 0.99);

    private final HistogramReads histogramReads;

    @Inject
    Distributions(HistogramReads histogramReads) {
        this.histogramReads = histogramReads;
    }

    /** Null when the metric is not stored as a distribution; its points are read then. */
    MetricSeries.Scan scan(MetricSeries.Config cfg, UUID projectId, Instant now) {
        if (cfg.aggregation().equals("last")) {
            return null;
        }
        Instant to = now.minus(LAG);
        Instant from = to.minus(Minutes.of(cfg.lookbackMinutes()));
        HistogramSeries.Result read = histogramReads.query(new Window(projectId, from, to), cfg.metricName(),
                (int) Math.min(Integer.MAX_VALUE, cfg.lookbackMinutes() + 1L), cfg.tags(), cfg.groupBy(), MetricSeries.MAX_SCANNED);
        Map<String, Histogram> merged = new TreeMap<>();
        read.groups().forEach((key, points) -> {
            Histogram h = merge(points.stream().map(HistogramPoint::histogram).toList());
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
        return new MetricSeries.Scan(series, read.truncated());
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
