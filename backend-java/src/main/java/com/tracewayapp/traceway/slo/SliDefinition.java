package com.tracewayapp.traceway.slo;

import com.tracewayapp.traceway.clientmetrics.Metric.Shape;
import com.tracewayapp.traceway.clientmetrics.MetricCatalog;
import com.tracewayapp.traceway.http.HttpException;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.monitors.store.SyntheticCheckRepository;
import com.tracewayapp.traceway.util.GoStrings;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.jdbi.v3.core.Handle;

/** A checked indicator, with its configuration in the form it is stored in. Two definitions that mean the same are equal. */
record SliDefinition(String kind, RawJson config, int bucketMinutes) {
    private static final int MAX_ATTRIBUTES = 10;
    private static final int MAX_MONITORS = 50;
    private static final int MAX_TAG_FILTERS = 20;
    private static final Set<Integer> METRIC_SLICES = Set.of(1, 5, 15, 60);
    private static final Set<String> AGGREGATIONS = Set.of("avg", "min", "max", "sum", "last", SliConfig.Metric.DISTRIBUTION);
    private static final Set<String> OPERATORS = Set.of("gt", "gte", "lt", "lte");

    private static HttpException refused(String message) {
        return HttpException.invalid(message);
    }

    /**
     * @param tx where the monitors of the definition are looked up, null to take their ids as they are
     * @param bucketMinutes the slice of a metric; every other kind is computed by the minute
     */
    static SliDefinition checked(SyntheticCheckRepository syntheticCheckRepository, Handle tx, UUID projectId, String kind,
            RawJson raw, int bucketMinutes) {
        if (!SliConfig.isKind(kind)) {
            throw refused("SLI kind must be one of: endpoint, span, task, monitor, metric, session.");
        }
        if (raw == null || raw.text().isEmpty()) {
            throw refused("SLI configuration is required.");
        }
        SliConfig config;
        try {
            config = SliConfig.parse(kind, raw);
        } catch (IOException e) {
            throw refused("The SLI configuration is not valid JSON.");
        }
        SliConfig canonical = switch (config) {
            case SliConfig.Endpoint c -> new SliConfig.Endpoint(GoStrings.trimSpace(c.endpoint()), c.good(),
                    latencyThreshold(c.good(), c.latencyThresholdMs()));
            case SliConfig.Span c -> span(c);
            case SliConfig.Task c -> new SliConfig.Task(GoStrings.trimSpace(c.taskName()));
            case SliConfig.Monitor c -> monitors(syntheticCheckRepository, tx, projectId, c);
            case SliConfig.Metric c -> metric(c, bucketMinutes);
            case SliConfig.Session c -> new SliConfig.Session(GoStrings.trimSpace(c.appVersion()), c.includeMessages());
        };
        return new SliDefinition(kind, RawJson.of(canonical), config instanceof SliConfig.Metric ? bucketMinutes : 1);
    }

    /** Whether a stored objective measures the same thing. */
    boolean sameAs(SyntheticCheckRepository syntheticCheckRepository, Slo stored) {
        try {
            return equals(checked(syntheticCheckRepository, null, stored.projectId(), stored.sliKind(), stored.sliConfig(), stored
                    .bucketMinutes()))
                    && bucketMinutes == stored.bucketMinutes();
        } catch (HttpException e) {
            return false;
        }
    }

    /** The threshold to store: an availability indicator has none. */
    private static double latencyThreshold(String good, double thresholdMs) {
        return switch (good) {
            case SliConfig.AVAILABILITY -> 0;
            case SliConfig.LATENCY -> {
                if (thresholdMs <= 0) {
                    throw refused("Latency threshold must be above 0 ms.");
                }
                yield thresholdMs;
            }
            default -> throw refused("Good condition must be availability or latency.");
        };
    }

    private static SliConfig.Span span(SliConfig.Span c) {
        if (c.kind() != null && (c.kind() < 0 || c.kind() > 5)) {
            throw refused("Span kind must be between 0 and 5.");
        }
        List<SliConfig.Attribute> given = c.attributes() == null ? List.of() : c.attributes();
        if (given.size() > MAX_ATTRIBUTES) {
            throw refused("At most " + MAX_ATTRIBUTES + " attribute filters are allowed.");
        }
        List<SliConfig.Attribute> attributes = new ArrayList<>(given.size());
        for (SliConfig.Attribute attribute : given) {
            String key = attribute == null ? "" : GoStrings.trimSpace(attribute.key());
            if (key.isEmpty()) {
                throw refused("Attribute filters need a key.");
            }
            if (key.contains("\"") || key.contains("\\") || GoStrings.utf8Length(key) > 256) {
                throw refused("Attribute keys cannot contain quotes or backslashes.");
            }
            if (attribute.value().isEmpty()) {
                throw refused("An attribute filter needs a value.");
            }
            attributes.add(new SliConfig.Attribute(key, attribute.value()));
        }
        return new SliConfig.Span(GoStrings.trimSpace(c.serviceName()), GoStrings.trimSpace(c.name()), c.kind(), attributes,
                c.good(), latencyThreshold(c.good(), c.latencyThresholdMs()));
    }

    private static SliConfig.Monitor monitors(SyntheticCheckRepository syntheticCheckRepository, Handle tx, UUID projectId,
            SliConfig.Monitor c) {
        List<Integer> given = c.checkIds() == null ? List.of() : c.checkIds();
        if (given.size() > MAX_MONITORS) {
            throw refused("At most " + MAX_MONITORS + " monitors are allowed.");
        }
        Set<Integer> ids = new LinkedHashSet<>();
        for (Integer id : given) {
            if (id == null || id < 1 || !ids.add(id)) {
                continue;
            }
            if (tx != null && syntheticCheckRepository.findByIdForProject(tx, id, projectId).isEmpty()) {
                throw refused("Monitor " + id + " was not found in this project.");
            }
        }
        if (ids.isEmpty()) {
            throw refused("Select at least one monitor.");
        }
        return new SliConfig.Monitor(List.copyOf(ids));
    }

    private static SliConfig.Metric metric(SliConfig.Metric c, int bucketMinutes) {
        Map<String, String> tags = c.tags() == null ? Map.of() : c.tags();
        SliConfig.Metric metric = new SliConfig.Metric(c.type().equals("metric") ? "" : c.type(), GoStrings.trimSpace(c.query()),
                GoStrings.trimSpace(c.metricName()), tags, c.aggregation(), c.operator(), c.threshold(), c.missingIsBad());
        boolean query = !metric.type().isEmpty() || !metric.query().isEmpty();
        if (query) {
            checkQuerySource(metric);
        } else {
            checkNamedMetric(metric);
        }
        if (!OPERATORS.contains(metric.operator())) {
            throw refused("Operator must be one of: gt, gte, lt, lte.");
        }
        if (metric.threshold() == null) {
            throw refused("Threshold is required.");
        }
        if (tags.size() > MAX_TAG_FILTERS) {
            throw refused("At most " + MAX_TAG_FILTERS + " tag filters are allowed.");
        }
        if (!METRIC_SLICES.contains(bucketMinutes)) {
            throw refused("Slice length must be 1, 5, 15 or 60 minutes.");
        }
        if (query) {
            SliQuery.check(metric, Duration.ofMinutes(bucketMinutes));
        }
        return metric;
    }

    private static void checkQuerySource(SliConfig.Metric c) {
        if (!c.readsQuery()) {
            throw refused("Choose promql or logql for a query source.");
        }
        if (!c.metricName().isEmpty() || !c.aggregation().isEmpty() || !c.tags().isEmpty()) {
            throw refused("Put metric names, filters and aggregations in the query.");
        }
        if (c.query().isEmpty()) {
            throw refused("Query is required.");
        }
    }

    private static void checkNamedMetric(SliConfig.Metric c) {
        if (c.metricName().isEmpty()) {
            throw refused("Metric name is required.");
        }
        if (!AGGREGATIONS.contains(c.aggregation())) {
            throw refused("Aggregation must be one of: avg, min, max, sum, last, distribution.");
        }
        boolean everyObservation = c.aggregation().equals(SliConfig.Metric.DISTRIBUTION);
        var cataloged = MetricCatalog.find(c.metricName());
        if (cataloged != null && (cataloged.shape() == Shape.DISTRIBUTION) != everyObservation) {
            throw refused(everyObservation ? "Every observation requires a distribution metric, not a counter."
                    : "Use Every observation for a client distribution metric.");
        }
        if (everyObservation && c.missingIsBad()) {
            throw refused("Missing data cannot be counted as bad observations for a distribution.");
        }
    }
}
