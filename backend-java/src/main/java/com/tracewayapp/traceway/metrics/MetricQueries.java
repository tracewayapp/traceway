package com.tracewayapp.traceway.metrics;

import com.tracewayapp.traceway.clientmetrics.Metric;
import com.tracewayapp.traceway.clientmetrics.MetricCatalog;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.Failed;
import com.tracewayapp.traceway.http.HttpException;
import com.tracewayapp.traceway.ingest.ClientSide;
import com.tracewayapp.traceway.ingest.registry.MetricRegistryRepository;
import com.tracewayapp.traceway.ingest.registry.RegisteredMetric;
import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.metrics.MetricQueryRequest.Item;
import com.tracewayapp.traceway.projects.ProjectCache;
import com.tracewayapp.traceway.queries.api.ClientWatch;
import com.tracewayapp.traceway.queries.promql.engine.Interruption;
import com.tracewayapp.traceway.queries.widget.WidgetQueries;
import com.tracewayapp.traceway.queries.widget.WidgetRequest;
import com.tracewayapp.traceway.queries.widget.WidgetResult;
import com.tracewayapp.traceway.telemetry.histogram.Histogram;
import com.tracewayapp.traceway.telemetry.histogram.HistogramAggregation;
import com.tracewayapp.traceway.telemetry.histogram.HistogramPoint;
import com.tracewayapp.traceway.telemetry.histogram.HistogramSeries;
import com.tracewayapp.traceway.telemetry.read.DeadlineExceededException;
import com.tracewayapp.traceway.telemetry.read.HistogramReads;
import com.tracewayapp.traceway.telemetry.read.MetricReads;
import com.tracewayapp.traceway.telemetry.read.TimePoint;
import com.tracewayapp.traceway.telemetry.read.Window;
import com.tracewayapp.traceway.util.GoQuote;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/** Answers the queries of a widget: point metrics, distributions and query sources. */
@Singleton
public final class MetricQueries {
    static final int MAX_GROUPS = 200;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final String HIDDEN_PROBLEM = "This widget's query could not be evaluated.";
    private static final Map<String, String> LANGUAGES = Map.of(WidgetQueries.PROMQL, "PromQL", WidgetQueries.LOGQL, "LogQL",
            WidgetQueries.TRACEQL, "TraceQL");

    private final Db db;
    private final MetricRegistryRepository metricRegistryRepository;
    private final MetricReads metricReads;
    private final HistogramReads histogramReads;
    private final ProjectCache projectCache;
    private final WidgetQueries widgetQueries;

    @Inject
    MetricQueries(Db db, MetricRegistryRepository metricRegistryRepository, MetricReads metricReads,
            HistogramReads histogramReads, ProjectCache projectCache, WidgetQueries widgetQueries) {
        this.db = db;
        this.metricRegistryRepository = metricRegistryRepository;
        this.metricReads = metricReads;
        this.histogramReads = histogramReads;
        this.projectCache = projectCache;
        this.widgetQueries = widgetQueries;
    }

    public record Result(String name, String unit, Map<String, ? extends List<? extends Record>> series,
                         @OmitEmpty boolean truncatedGroups) {}

    public record Response(List<Result> results, int intervalMinutes) {}

    /** Throws a {@link HttpException} for what the user can change. */
    public Response run(Ctx c, UUID projectId, MetricQueryRequest request, boolean hideQueryText) {
        MetricQueryRequest checked;
        try {
            checked = request.checked();
        } catch (HttpException r) {
            throw hideQueryText ? new HttpException(r.status(), HIDDEN_PROBLEM) : r;
        }
        Run queries = new Run(projectId, checked, hideQueryText);
        try {
            return ClientWatch.reads(c, queries.interruption, queries::answer);
        } catch (DeadlineExceededException e) {
            throw new HttpException(504, "metric query timed out after " + TIMEOUT.toSeconds()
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

        private Response answer() {
            try {
                registry = db.transaction(tx -> metricRegistryRepository.findByProject(tx, projectId)).stream()
                        .collect(Collectors.toMap(RegisteredMetric::name, Function.identity(), (first, last) -> last));
            } catch (RuntimeException e) {
                if (!interruption.isCanceled() && !interruption.isExpired()) {
                    Log.error("failed to load metric registry for query", e);
                }
            }
            clientProject = ClientSide.is(projectCache.getById(projectId));
            List<Result> results = new ArrayList<>();
            for (Item q : request.queries()) {
                results.add(WidgetQueries.isQuerySource(q.type())
                        ? Failed.within("query " + q.type(), "failed to evaluate " + LANGUAGES.get(q.type()) + " "
                                + GoQuote.quote(q.query()), () -> evaluate(q))
                        : read(q));
            }
            return new Response(results, request.intervalMinutes());
        }

        private Result evaluate(Item q) {
            Set<String> counters = registry.values().stream().filter(r -> r.metricType().equals("counter"))
                    .map(RegisteredMetric::name).collect(Collectors.toSet());
            WidgetResult result = widgetQueries.run(q.type(), new WidgetRequest(projectId, q.query(), q.filters(), counters,
                    request.from(), request.to(), request.intervalMinutes(), q.instant(), request.wholeRange(), hideQueryText,
                    interruption));
            if (result.failed()) {
                throw new HttpException(result.status(), hideQueryText && result.status() == 422 ? HIDDEN_PROBLEM : result
                        .problem());
            }
            return new Result(hideQueryText ? LANGUAGES.get(q.type()) : q.query(), "", result.series(), result.truncated());
        }

        private Result read(Item q) {
            String aggregation = q.aggregation().isEmpty() ? "avg" : q.aggregation();
            RegisteredMetric registered = registry.get(q.name());
            String unit = registered == null ? "" : registered.unit();
            Metric catalog = MetricCatalog.find(q.name());
            if (isDistribution(q.name(), aggregation, registered, catalog)) {
                return Failed.within(spanName(q, aggregation), "failed to query metric " + q.name(),
                        () -> distribution(q, aggregation, unit.isEmpty() && catalog != null ? catalog.unit() : unit, catalog));
            }
            if (HistogramAggregation.isHistogramOnly(aggregation)) {
                throw HttpException.invalid(aggregation + " needs a distribution metric, and " + q.name() + " is not one");
            }
            return Failed.within(spanName(q, aggregation), "failed to query metric " + q.name(),
                    () -> points(q, aggregation, unit));
        }

        private static String spanName(Item q, String aggregation) {
            return "query metric: " + q.name() + " agg=" + aggregation + (q.groupBy().isEmpty() ? "" : " group=" + q.groupBy())
                    + (q.filters().isEmpty() ? "" : " filters=" + q.filters().size());
        }

        private Result points(Item q, String aggregation, String unit) {
            MetricReads.Query query = new MetricReads.Query(window, q.name(), request.intervalMinutes(), aggregation, q.filters(),
                    q.groups(), MAX_GROUPS);
            MetricReads.Groups read = metricReads.query(query);
            Map<String, List<TimePoint>> series = read.byKey();
            if (request.wholeRange()) {
                Map<String, List<TimePoint>> counts = aggregation.equals("avg")
                        ? metricReads.query(query.withAggregation("count")).byKey() : Map.of();
                series = WholeRange.merge(series, counts, aggregation, request.from(), request.to(), request.intervalMinutes());
            }
            return new Result(q.name(), pointUnit(aggregation, unit), series, read.truncated());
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
            return registered.metricType().equals("histogram") || clientProject && cataloged;
        }

        private Result distribution(Item q, String aggregation, String unit, Metric catalog) {
            if (aggregation.equals("last")) {
                throw HttpException.invalid(q.name() + " is a distribution; last does not apply to it."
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
            return new Result(q.name(), distributionUnit(aggregation, unit), series, read.truncated());
        }

        private static double goodThreshold(Item q, Metric catalog) {
            if (q.threshold() != null) {
                return q.threshold();
            }
            if (catalog == null || !(catalog.good() > 0)) {
                throw HttpException.invalid("good_ratio needs a threshold: the share of observations at or under it");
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
