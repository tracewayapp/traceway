package com.tracewayapp.traceway.services.metrics;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.dto.metrics.MetricQueryItem;
import com.tracewayapp.traceway.dto.metrics.MetricQueryRequest;
import com.tracewayapp.traceway.dto.metrics.MetricQueryResponse;
import com.tracewayapp.traceway.dto.metrics.MetricQueryResult;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.metrics.RegisteredMetric;
import com.tracewayapp.traceway.models.telemetry.TimePoint;
import com.tracewayapp.traceway.models.telemetry.histogram.Histogram;
import com.tracewayapp.traceway.models.telemetry.histogram.HistogramAggregation;
import com.tracewayapp.traceway.models.telemetry.histogram.HistogramPoint;
import com.tracewayapp.traceway.models.telemetry.histogram.HistogramSeries;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.query.api.ClientWatch;
import com.tracewayapp.traceway.query.promql.engine.Interruption;
import com.tracewayapp.traceway.repositories.telemetry.DeadlineExceededException;
import com.tracewayapp.traceway.repositories.telemetry.HistogramReads;
import com.tracewayapp.traceway.repositories.telemetry.MetricReads;
import com.tracewayapp.traceway.repositories.transactional.MetricRegistryRepository;
import com.tracewayapp.traceway.services.clientmetrics.Metric;
import com.tracewayapp.traceway.services.clientmetrics.MetricCatalog;
import com.tracewayapp.traceway.services.ingest.ClientSide;
import com.tracewayapp.traceway.services.metrics.widget.WidgetQueries;
import com.tracewayapp.traceway.services.metrics.widget.WidgetQuery;
import com.tracewayapp.traceway.services.metrics.widget.WidgetResult;
import com.tracewayapp.traceway.services.projects.ProjectCache;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

/** Answers the queries of a widget: point metrics, distributions and query sources. */
@Service
public class MetricQueries {
    private static final int MAX_GROUPS = 200;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final String HIDDEN_PROBLEM = "This widget's query could not be evaluated.";

    private final MetricRegistryRepository metricRegistryRepository;
    private final MetricReads metricReads;
    private final HistogramReads histogramReads;
    private final ProjectCache projectCache;
    private final WidgetQueries widgetQueries;

    MetricQueries(MetricRegistryRepository metricRegistryRepository, MetricReads metricReads,
            HistogramReads histogramReads, ProjectCache projectCache, WidgetQueries widgetQueries) {
        this.metricRegistryRepository = metricRegistryRepository;
        this.metricReads = metricReads;
        this.histogramReads = histogramReads;
        this.projectCache = projectCache;
        this.widgetQueries = widgetQueries;
    }

    /**
     * Refuses what the user can change.
     *
     * @param hideQueryText for viewers of a shared dashboard, who must not learn what its widgets query
     * @param clientGone ends the queries once nobody waits for them
     */
    public MetricQueryResponse run(UUID projectId, MetricQueryRequest request, boolean hideQueryText,
            BooleanSupplier clientGone) {
        MetricQueryRequest checked;
        try {
            checked = MetricQueryRules.checked(request);
        } catch (ApiException e) {
            throw hideQueryText ? new ApiException(e.status(), HIDDEN_PROBLEM) : e;
        }
        Run queries = new Run(projectId, checked, hideQueryText);
        try {
            return ClientWatch.reads(clientGone, queries.interruption, queries::answer);
        } catch (DeadlineExceededException e) {
            throw new ApiException(504, "metric query timed out after " + TIMEOUT.toSeconds()
                    + "s; narrow the time range or send fewer queries");
        }
    }

    /** The queries of one request. */
    private final class Run {
        private final UUID projectId;
        private final MetricQueryRequest request;
        /** Leaves the text of a query source out of its answer, for viewers of a shared dashboard. */
        private final boolean hideQueryText;
        private final Window window;
        private final Interruption interruption = Interruption.after(TIMEOUT);
        private Map<String, RegisteredMetric> registry = Map.of();
        private boolean clientProject;

        Run(UUID projectId, MetricQueryRequest request, boolean hideQueryText) {
            this.projectId = projectId;
            this.request = request;
            this.hideQueryText = hideQueryText;
            this.window = new Window(projectId, request.from(), request.to());
        }

        private MetricQueryResponse answer() {
            loadRegistry();
            clientProject = ClientSide.is(projectCache.getById(projectId));
            List<MetricQueryResult> results = new ArrayList<>();
            for (MetricQueryItem query : request.queries()) {
                results.add(WidgetQueries.isQuerySource(query.type()) ? evaluate(query) : read(query));
            }
            return new MetricQueryResponse(results, request.intervalMinutes());
        }

        /** Without it the queries still have an answer, if one without units. */
        private void loadRegistry() {
            try {
                registry = metricRegistryRepository.findByProject(projectId).stream()
                        .collect(Collectors.toMap(RegisteredMetric::name, Function.identity(), (_, last) -> last));
            } catch (RuntimeException e) {
                if (!interruption.isCanceled() && !interruption.isExpired()) {
                    Log.error("failed to load metric registry for query", e);
                }
            }
        }

        private MetricQueryResult evaluate(MetricQueryItem source) {
            Set<String> counters = registry.values().stream()
                    .filter(metric -> metric.metricType().equals(MetricRegistration.COUNTER))
                    .map(RegisteredMetric::name).collect(Collectors.toSet());
            WidgetResult result;
            try (var _ = Monitoring.startSpan("query " + source.type())) {
                result = widgetQueries.run(source.type(), new WidgetQuery(projectId, source.query(), source.filters(), counters,
                        request.from(), request.to(), request.intervalMinutes(), source.instant(), request.wholeRange(),
                        hideQueryText, interruption));
            }
            if (result.failed()) {
                throw new ApiException(result.status(),
                        hideQueryText && result.status() == 422 ? HIDDEN_PROBLEM : result.problem());
            }
            return new MetricQueryResult(hideQueryText ? WidgetQueries.language(source.type()) : source.query(), "",
                    result.series(), result.truncated());
        }

        private MetricQueryResult read(MetricQueryItem q) {
            String aggregation = q.aggregation().isEmpty() ? "avg" : q.aggregation();
            RegisteredMetric registered = registry.get(q.name());
            String unit = registered == null ? "" : registered.unit();
            Metric catalog = MetricCatalog.find(q.name());
            if (isDistribution(q.name(), aggregation, registered, catalog)) {
                try (var _ = Monitoring.startSpan(spanName(q, aggregation))) {
                    return distribution(q, aggregation, unit.isEmpty() && catalog != null ? catalog.unit() : unit, catalog);
                }
            }
            if (HistogramAggregation.isHistogramOnly(aggregation)) {
                throw ApiException.invalid(aggregation + " needs a distribution metric, and " + q.name() + " is not one");
            }
            try (var _ = Monitoring.startSpan(spanName(q, aggregation))) {
                return points(q, aggregation, unit);
            }
        }

        private static String spanName(MetricQueryItem q, String aggregation) {
            return "query metric: " + q.name() + " agg=" + aggregation + (q.groupBy().isEmpty() ? "" : " group=" + q.groupBy())
                    + (q.filters().isEmpty() ? "" : " filters=" + q.filters().size());
        }

        private MetricQueryResult points(MetricQueryItem q, String aggregation, String unit) {
            MetricReads.Query query = new MetricReads.Query(window, q.name(), request.intervalMinutes(), aggregation, q.filters(),
                    q.groups(), MAX_GROUPS);
            MetricReads.Groups read = metricReads.query(query);
            Map<String, List<TimePoint>> series = read.byKey();
            if (request.wholeRange()) {
                Map<String, List<TimePoint>> counts = aggregation.equals("avg")
                        ? metricReads.query(query.withAggregation("count")).byKey() : Map.of();
                series = WholeRange.merge(series, counts, aggregation, request.from(), request.to(), request.intervalMinutes());
            }
            return new MetricQueryResult(q.name(), pointUnit(aggregation, unit), series, read.truncated());
        }

        /**
         * A metric nothing has reported yet is not in the registry. A percentile of it is an empty chart, not a mistake: a
         * dashboard is installed before its data. A client project's catalog distribution is one whatever its registry row says:
         * an earlier release registered it as a gauge, and that row is only upgraded by the next client that reports it.
         */
        private boolean isDistribution(String name, String aggregation, RegisteredMetric registered, Metric catalog) {
            boolean cataloged = catalog != null && catalog.shape() == Metric.Shape.DISTRIBUTION;
            if (registered == null) {
                return cataloged || HistogramAggregation.isHistogramOnly(aggregation);
            }
            return registered.metricType().equals(MetricRegistration.HISTOGRAM) || clientProject && cataloged;
        }

        private MetricQueryResult distribution(MetricQueryItem q, String aggregation, String unit, Metric catalog) {
            if (aggregation.equals("last")) {
                throw ApiException.invalid(q.name() + " is a distribution; last does not apply to it."
                        + " Use a percentile, avg, min, max, sum, count or rate");
            }
            double threshold = aggregation.equals(HistogramAggregation.GOOD_RATIO) ? goodThreshold(q, catalog) : 0;
            HistogramSeries.Result read = histogramReads.query(window, q.name(), request.intervalMinutes(), q.filters(),
                    q.groups(), MAX_GROUPS);
            Map<String, List<TimePoint>> series = new TreeMap<>();
            read.groups().forEach((key, points) -> series.put(key, chart(points).stream()
                    .map(p -> new TimePoint(p.timestamp(), aggregation.equals("rate")
                            ? p.histogram().count() / (request.intervalMinutes() * 60.0)
                            : HistogramAggregation.of(p.histogram(), aggregation, threshold))).toList()));
            return new MetricQueryResult(q.name(), distributionUnit(aggregation, unit), series, read.truncated());
        }

        private static double goodThreshold(MetricQueryItem q, Metric catalog) {
            if (q.threshold() != null) {
                return q.threshold();
            }
            if (catalog == null || !(catalog.good() > 0)) {
                throw ApiException.invalid("good_ratio needs a threshold: the share of observations at or under it");
            }
            return catalog.good();
        }

        private List<HistogramPoint> chart(List<HistogramPoint> points) {
            if (!request.wholeRange()) {
                return HistogramPoint.spread(points, request.intervalMinutes(), request.from(), request.to());
            }
            if (points.size() <= 1) {
                return points;
            }
            Histogram merged = new Histogram();
            points.forEach(p -> merged.merge(p.histogram()));
            return List.of(new HistogramPoint(request.from(), merged, 0));
        }

        private static String distributionUnit(String aggregation, String unit) {
            return switch (aggregation) {
                case HistogramAggregation.GOOD_RATIO -> "1";
                case "count" -> "count";
                case "rate" -> "count/s";
                default -> unit;
            };
        }

        private static String pointUnit(String aggregation, String unit) {
            return switch (aggregation) {
                case "count" -> "count";
                case "rate" -> switch (unit) {
                    // Seconds per second are a ratio.
                    case "s" -> "1";
                    case "" -> "count/s";
                    default -> unit + "/s";
                };
                default -> unit;
            };
        }
    }
}
