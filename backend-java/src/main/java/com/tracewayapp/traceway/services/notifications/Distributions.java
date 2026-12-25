package com.tracewayapp.traceway.services.notifications;

import com.tracewayapp.traceway.models.notifications.MetricRuleConfig;
import com.tracewayapp.traceway.models.notifications.SeriesValue;
import com.tracewayapp.traceway.models.telemetry.histogram.Histogram;
import com.tracewayapp.traceway.models.telemetry.histogram.HistogramAggregation;
import com.tracewayapp.traceway.models.telemetry.histogram.HistogramPoint;
import com.tracewayapp.traceway.models.telemetry.histogram.HistogramSeries;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import com.tracewayapp.traceway.repositories.telemetry.HistogramReads;
import com.tracewayapp.traceway.services.clientmetrics.Metric;
import com.tracewayapp.traceway.services.clientmetrics.MetricCatalog;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import org.springframework.stereotype.Service;

/** A {@code metric_threshold} rule over a metric stored as a distribution. */
@Service
public class Distributions {
    /** Clients upload when their page is hidden or every few minutes, so the last minutes are still filling. */
    static final Duration LAG = Duration.ofMinutes(2);
    /** The p95 of three page views is not a p95. */
    private static final int DEFAULT_MIN_COUNT = 10;

    private final HistogramReads histogramReads;

    Distributions(HistogramReads histogramReads) {
        this.histogramReads = histogramReads;
    }

    /** Null when the metric is not stored as a distribution; its points are read then. */
    MetricSeries.Scan scan(MetricRuleConfig cfg, UUID projectId, Instant now) {
        if (cfg.aggregation().equals("last")) {
            return null;
        }
        Instant to = now.minus(LAG);
        Instant from = to.minus(Minutes.of(cfg.lookbackMinutes()));
        HistogramSeries.Result read = histogramReads.query(new Window(projectId, from, to), cfg.metricName(),
                (int) Math.min(Integer.MAX_VALUE, cfg.lookbackMinutes() + 1L), cfg.tags(), cfg.groupBy(),
                SeriesValue.MAX_SCANNED);
        Map<String, Histogram> merged = new TreeMap<>();
        read.groups().forEach((key, points) -> {
            Histogram h = merge(points.stream().map(HistogramPoint::histogram).toList());
            if (h.count() > 0) {
                merged.put(key, h);
            }
        });
        // Without rows this is a distribution nobody sent, which has nothing to evaluate, or a point metric. good_ratio
        // exists for distributions only.
        if (merged.isEmpty() && !cfg.aggregation().equals(HistogramAggregation.GOOD_RATIO) && !isDistribution(cfg.metricName())) {
            return null;
        }
        List<SeriesValue> series = new ArrayList<>();
        merged.forEach((key, h) -> {
            Double value = value(h, cfg);
            series.add(new SeriesValue(cfg.groupBy().isEmpty() ? "" : key, value == null ? 0 : value, value == null, ""));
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
    static Double value(Histogram h, MetricRuleConfig cfg) {
        switch (cfg.aggregation()) {
            case "count", "sum" -> {
                return HistogramAggregation.of(h, cfg.aggregation(), 0);
            }
            case "max", "min" -> {
                // An extreme was observed, it is not an estimate: one frozen page is a frozen page.
                if (cfg.minCount() <= 0) {
                    return HistogramAggregation.of(h, cfg.aggregation(), 0);
                }
            }
            default -> { }
        }
        if (h.effectiveCount() < (cfg.minCount() <= 0 ? DEFAULT_MIN_COUNT : cfg.minCount())) {
            return null;
        }
        if (cfg.aggregation().equals(HistogramAggregation.GOOD_RATIO)) {
            double threshold = cfg.goodThreshold();
            if (threshold <= 0) {
                Metric metric = MetricCatalog.find(cfg.metricName());
                threshold = metric == null ? 0 : metric.good();
            }
            if (threshold <= 0) {
                return null;
            }
            return 100 * HistogramAggregation.of(h, HistogramAggregation.GOOD_RATIO, threshold);
        }
        return HistogramAggregation.of(h, cfg.aggregation(), 0);
    }
}
