package com.tracewayapp.traceway.models.slo;

import com.tracewayapp.traceway.json.IntSize;
import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.json.RawJson;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import tools.jackson.core.JacksonException;

/** What an indicator measures; one shape per kind. */
public sealed interface SliConfig {
    String AVAILABILITY = "availability";
    String LATENCY = "latency";
    String PROMQL = "promql";
    String LOGQL = "logql";

    record Endpoint(String endpoint, String good, double latencyThresholdMs) implements SliConfig {}

    record Attribute(String key, String value) {}

    record Span(String serviceName, String name, @IntSize(IntSize.Type.INT32) Integer kind, List<Attribute> attributes, String good,
                double latencyThresholdMs) implements SliConfig {}

    record Task(String taskName) implements SliConfig {}

    record Monitor(List<Integer> checkIds) implements SliConfig {}

    /**
     * A metric by name, or one number per slice from a query when {@code type} is set.
     *
     * @param missingIsBad whether a slice without a value counts against the objective
     */
    record Metric(@OmitEmpty String type, @OmitEmpty String query, @OmitEmpty String metricName, Map<String, String> tags,
                  @OmitEmpty String aggregation, String operator, Double threshold, boolean missingIsBad) implements SliConfig {
        /** Counts every observation of a distribution, not slices: "75% of page views have an LCP under 2.5 s". */
        public static final String DISTRIBUTION = "distribution";

        public boolean readsQuery() {
            return type.equals(PROMQL) || type.equals(LOGQL);
        }

        /** Whether a value is on the good side of the threshold. */
        public boolean isGood(double value) {
            return switch (operator) {
                case "gt" -> value > limit();
                case "gte" -> value >= limit();
                case "lt" -> value < limit();
                case "lte" -> value <= limit();
                default -> false;
            };
        }

        public double limit() {
            return threshold == null ? 0 : threshold;
        }
    }

    record Session(String appVersion, boolean includeMessages) implements SliConfig {}

    /** Whether the kind is one of those above. */
    static boolean isKind(String kind) {
        return type(kind) != null;
    }

    private static Class<? extends SliConfig> type(String kind) {
        return switch (kind) {
            case "endpoint" -> Endpoint.class;
            case "span" -> Span.class;
            case "task" -> Task.class;
            case "monitor" -> Monitor.class;
            case "metric" -> Metric.class;
            case "session" -> Session.class;
            default -> null;
        };
    }

    static SliConfig parse(String kind, RawJson raw) throws IOException {
        Class<? extends SliConfig> type = type(kind);
        if (type == null) {
            throw new IOException("unknown SLI kind \"" + kind + "\"");
        }
        try {
            return RawJson.decode(raw == null || raw.text().isEmpty() ? RawJson.EMPTY_OBJECT : raw, type);
        } catch (JacksonException e) {
            throw new IOException(e.getMessage(), e);
        }
    }
}
