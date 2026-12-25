package com.tracewayapp.traceway.models.telemetry.histogram;

import java.util.Map;
import org.jspecify.annotations.Nullable;

/** The one number an aggregation makes of a histogram. */
public final class HistogramAggregation {
    /** The share of observations at or under a threshold. */
    public static final String GOOD_RATIO = "good_ratio";
    private static final Map<String, Double> QUANTILES =
            Map.of("p50", 0.5, "p75", 0.75, "p90", 0.9, "p95", 0.95, "p99", 0.99);

    private HistogramAggregation() {}

    /** The rank a percentile such as {@code p95} asks for; null for any other aggregation. */
    public static @Nullable Double quantile(String aggregation) {
        return QUANTILES.get(aggregation);
    }

    /** Whether only distributions answer the aggregation: single points have no percentiles. */
    public static boolean isHistogramOnly(String aggregation) {
        return QUANTILES.containsKey(aggregation) || GOOD_RATIO.equals(aggregation);
    }

    /** 0 without observations; an unknown aggregation is the average. */
    public static double of(Histogram h, String aggregation, double threshold) {
        if (!(h.count() > 0)) {
            return 0;
        }
        Double quantile = QUANTILES.get(aggregation);
        if (quantile != null) {
            return h.quantile(quantile);
        }
        return switch (aggregation) {
            case GOOD_RATIO -> h.countAtOrBelow(threshold) / h.count();
            case "min" -> h.min();
            case "max" -> h.max();
            case "sum" -> h.sum();
            case "count" -> h.count();
            default -> h.sum() / h.count();
        };
    }
}
