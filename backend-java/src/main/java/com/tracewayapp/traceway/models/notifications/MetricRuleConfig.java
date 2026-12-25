package com.tracewayapp.traceway.models.notifications;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The stored settings of a {@code metric_threshold} rule.
 *
 * @param minCount      for distributions: the observations a series needs before it is judged
 * @param goodThreshold for distributions: the limit {@code good_ratio} counts under
 */
public record MetricRuleConfig(String metricName, String operator, double thresholdValue, String aggregation,
        long lookbackMinutes, Map<String, String> tags, List<String> groupBy, long minCount, double goodThreshold) {
    private static final int DEFAULT_LOOKBACK_MINUTES = 5;

    public MetricRuleConfig {
        lookbackMinutes = lookbackMinutes <= 0 ? DEFAULT_LOOKBACK_MINUTES : lookbackMinutes;
        tags = Objects.requireNonNullElse(tags, Map.of());
        groupBy = Objects.requireNonNullElse(groupBy, List.of());
    }

    /** A series with too little to judge never breaches. */
    public boolean breaches(SeriesValue series) {
        return !series.insufficient() && switch (operator) {
            case "gt" -> series.value() > thresholdValue;
            case "gte" -> series.value() >= thresholdValue;
            case "lt" -> series.value() < thresholdValue;
            case "lte" -> series.value() <= thresholdValue;
            case "eq" -> series.value() == thresholdValue;
            default -> false;
        };
    }
}
