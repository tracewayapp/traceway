package com.tracewayapp.traceway.queries.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.BodyErrors;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.Handler;
import com.tracewayapp.traceway.ingest.registry.MetricRegistryRepository;
import com.tracewayapp.traceway.ingest.registry.RegisteredMetric;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.monitoring.TracedSpan;
import com.tracewayapp.traceway.queries.QueryError;
import com.tracewayapp.traceway.queries.promql.engine.Interruption;
import com.tracewayapp.traceway.queries.promql.engine.QueryValue;
import com.tracewayapp.traceway.queries.promql.labels.Matcher;
import com.tracewayapp.traceway.queries.promquery.MetricLookup;
import com.tracewayapp.traceway.queries.promquery.MetricNames;
import com.tracewayapp.traceway.queries.promquery.PromQuery;
import com.tracewayapp.traceway.queries.promquery.PromRequest;
import com.tracewayapp.traceway.queries.promquery.PromResult;
import com.tracewayapp.traceway.queries.text.GoStrings;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The read side of the Prometheus HTTP API over one project's metrics, so that Grafana and other PromQL clients can use
 * Traceway as a Prometheus data source at {@code /api/prometheus/<projectId>}.
 */
@Singleton
public final class PrometheusApi {
    /** The release whose engine evaluates the queries. Grafana reads it to decide which features to offer. */
    private static final String VERSION = "3.16.0";
    private static final Duration DEFAULT_LOOKUP_RANGE = Duration.ofHours(24);
    private static final Duration MAX_RANGE = Duration.ofDays(731);
    private static final String TRUNCATED = "results truncated due to limit";
    private static final int CLIENT_CLOSED_REQUEST = 499;

    private final Db db;
    private final MetricRegistryRepository metricRegistryRepository;
    private final PromQuery promQuery;

    @Inject
    PrometheusApi(Db db, MetricRegistryRepository metricRegistryRepository, PromQuery promQuery) {
        this.db = db;
        this.metricRegistryRepository = metricRegistryRepository;
        this.promQuery = promQuery;
    }

    private record Response(
        String status, @JsonInclude(JsonInclude.Include.NON_NULL) Object data, @OmitEmpty String errorType, @OmitEmpty String error,
        @OmitEmpty List<String> warnings, @OmitEmpty List<String> infos
    ) {}

    private record QueryData(String resultType, ResultJson result) {}

    private record Metadata(String type, String help, String unit) {}

    /** Answers what a handler throws in the error format of the API. */
    public static Handler answering(Handler handler) {
        return c -> {
            try {
                handler.handle(c);
            } catch (QueryError e) {
                fail(c, e);
            } catch (BodyErrors.MaxBytesException e) {
                c.json(413, new Response("error", null, QueryError.Type.BAD_DATA.toString(), "the request body is too large", null, null));
            }
        };
    }

    private static void fail(Ctx c, QueryError e) {
        int status = switch (e.type()) {
            case BAD_DATA -> 400;
            case EXECUTION -> 422;
            case TIMEOUT -> 503;
            case CANCELED -> CLIENT_CLOSED_REQUEST;
            case INTERNAL -> 500;
        };
        String message = e.getMessage();
        if (e.type() == QueryError.Type.INTERNAL) {
            c.error(new IllegalStateException("prometheus API: " + message, e));
            message = "the metrics could not be read";
        }
        c.json(status, new Response("error", null, e.type().toString(), message, null, null));
    }

    private static void succeed(Ctx c, Object data, List<String> warnings, List<String> infos) {
        c.json(200, new Response("success", data, null, null, warnings, infos));
    }

    private static void succeed(Ctx c, Object data) {
        succeed(c, data, null, null);
    }

    private static QueryError invalid(String parameter, String problem) {
        return QueryError.badData("invalid parameter \"" + parameter + "\": " + problem);
    }

    private static <T> T read(QueryForm form, String parameter, Function<String, T> parse) {
        try {
            return parse.apply(form.get(parameter));
        } catch (QueryError e) {
            throw invalid(parameter, e.getMessage());
        }
    }

    private static Instant time(QueryForm form, String parameter, Instant fallback) {
        return form.get(parameter).isEmpty() ? fallback : read(form, parameter, Parameters::prometheusTime);
    }

    private static Instant requiredTime(QueryForm form, String parameter) {
        Instant time = time(form, parameter, null);
        if (time == null) {
            throw invalid(parameter, "missing");
        }
        return time;
    }

    /** Zero for none. */
    private static int limit(QueryForm form) {
        String text = form.get("limit");
        Long limit = text.isEmpty() ? Long.valueOf(0) : GoStrings.tryParseLong(text);
        if (limit == null || limit < 0) {
            throw QueryError.badData("limit must be a non-negative number");
        }
        return (int) Math.min(limit, Integer.MAX_VALUE);
    }

    public void query(Ctx c) throws BodyErrors.MaxBytesException {
        QueryForm form = QueryForm.of(c);
        Instant at = time(form, "time", Instant.now());
        run(c, form, at, at, null);
    }

    public void queryRange(Ctx c) throws BodyErrors.MaxBytesException {
        QueryForm form = QueryForm.of(c);
        Instant start = requiredTime(form, "start");
        Instant end = requiredTime(form, "end");
        requireOrder(start, end);
        Duration range = Duration.between(start, end);
        if (range.compareTo(MAX_RANGE) > 0) {
            throw QueryError.badData("the time range must be at most " + MAX_RANGE.toDays() + " days");
        }
        Duration step = read(form, "step", Parameters::duration);
        if (!step.isPositive()) {
            throw QueryError.badData("zero or negative query resolution step widths are not accepted. Try a positive integer");
        }
        if (step.compareTo(Duration.ofMillis(1)) < 0) {
            throw QueryError.badData("the query resolution step must be at least 1ms");
        }
        if (range.dividedBy(step) > PromQuery.MAX_POINTS_PER_SERIES) {
            throw QueryError.badData("exceeded maximum resolution of " + PromQuery.MAX_POINTS_PER_SERIES
                + " points per timeseries. Try decreasing the query resolution (?step=XX)");
        }
        run(c, form, start, end, step);
    }

    private static void requireOrder(Instant start, Instant end) {
        if (end.isBefore(start)) {
            throw QueryError.badData("end timestamp must not be before start time");
        }
    }

    private void run(Ctx c, QueryForm form, Instant start, Instant end, Duration step) {
        String query = form.get("query");
        if (com.tracewayapp.traceway.util.GoStrings.trimSpace(query).isEmpty()) {
            throw invalid("query", "empty query");
        }
        int limit = limit(form);
        Duration lookback = form.get("lookback_delta").isEmpty() ? null : read(form, "lookback_delta", Parameters::duration);
        if (lookback != null && lookback.isNegative()) {
            throw invalid("lookback_delta", "must be positive");
        }
        Duration timeout = form.get("timeout").isEmpty() ? PromQuery.TIMEOUT : read(form, "timeout", Parameters::duration);
        if (!timeout.isPositive()) {
            throw invalid("timeout", "must be positive");
        }
        Interruption interruption = Interruption.after(timeout.compareTo(PromQuery.TIMEOUT) < 0 ? timeout : PromQuery.TIMEOUT);
        UUID projectId = AuthContext.projectId(c);
        Set<String> counters = registry(projectId, interruption).stream()
            .filter(metric -> metric.metricType().equals("counter")).map(RegisteredMetric::name).collect(Collectors.toSet());
        PromResult result;
        try (TracedSpan _ = Monitoring.startSpan("promql query")) {
            PromRequest request = new PromRequest(projectId, query, null, start, end, step, Map.of(), counters, false, lookback,
                interruption);
            result = ClientWatch.during(c::clientGone, interruption, () -> promQuery.run(request));
        }
        QueryValue value = first(result.value(), limit);
        List<String> warnings = new ArrayList<>(result.warnings());
        if (value != result.value()) {
            warnings.add(TRUNCATED);
        }
        succeed(c, new QueryData(value.type().toString(), new ResultJson(value)), warnings, result.infos());
    }

    /** The value itself unless it has more series than the limit. */
    private static QueryValue first(QueryValue value, int limit) {
        if (limit == 0) {
            return value;
        }
        return switch (value) {
            case QueryValue.Matrix(var series) when series.size() > limit -> new QueryValue.Matrix(series.subList(0, limit));
            case QueryValue.Vector(var samples) when samples.size() > limit -> new QueryValue.Vector(samples.subList(0, limit));
            default -> value;
        };
    }

    private List<RegisteredMetric> registry(UUID projectId, Interruption interruption) {
        try {
            List<RegisteredMetric> registry = db.transaction(tx -> metricRegistryRepository.findByProject(tx, projectId));
            if (!interruption.isExpired()) {
                return registry;
            }
        } catch (RuntimeException e) {
            if (!interruption.isExpired()) {
                throw new QueryError(QueryError.Type.INTERNAL, "failed to load the metric registry: " + e.getMessage(), e);
            }
        }
        throw new QueryError(QueryError.Type.TIMEOUT, "the query timed out after " + PromQuery.TIMEOUT.toSeconds()
            + "s; shorten the range or add label matchers");
    }

    private static MetricLookup lookup(Ctx c, QueryForm form, boolean requireSelector) {
        UUID projectId = AuthContext.projectId(c);
        Instant end = time(form, "end", Instant.now());
        Instant start = time(form, "start", end.minus(DEFAULT_LOOKUP_RANGE));
        requireOrder(start, end);
        // Clients such as Grafana ask for every label since the epoch; nothing older than the longest metric range is read.
        if (Duration.between(start, end).compareTo(MAX_RANGE) > 0) {
            start = end.minus(MAX_RANGE);
        }
        List<String> selectors = form.all("match[]");
        if (selectors.size() > PromQuery.MAX_MATCH_SELECTORS) {
            throw QueryError.badData(selectors.size() + " match[] selectors were sent; send at most " + PromQuery.MAX_MATCH_SELECTORS);
        }
        List<List<Matcher>> parsed = selectors.stream().map(PromQuery::parseSelector).toList();
        if (requireSelector && parsed.isEmpty()) {
            throw QueryError.badData("no match[] parameter provided");
        }
        return new MetricLookup(projectId, parsed, start, end, Interruption.after(PromQuery.TIMEOUT));
    }

    private static <T> void answer(
        Ctx c, MetricLookup lookup, Function<MetricLookup, MetricLookup.Answer<T>> read, int limit, Function<T, Object> json
    ) {
        MetricLookup.Answer<T> answer = ClientWatch.during(c::clientGone, lookup.interruption(), () -> read.apply(lookup));
        List<T> values = answer.values();
        List<String> warnings = new ArrayList<>(answer.warnings());
        if (limit > 0 && values.size() > limit) {
            values = values.subList(0, limit);
            warnings.add(TRUNCATED);
        }
        succeed(c, values.stream().map(json).toList(), warnings, null);
    }

    public void series(Ctx c) throws BodyErrors.MaxBytesException {
        QueryForm form = QueryForm.of(c);
        MetricLookup lookup = lookup(c, form, true);
        int limit = limit(form);
        answer(c, lookup, promQuery::series, limit, ResultJson::object);
    }

    public void labels(Ctx c) throws BodyErrors.MaxBytesException {
        QueryForm form = QueryForm.of(c);
        MetricLookup lookup = lookup(c, form, false);
        int limit = limit(form);
        answer(c, lookup, promQuery::labelNames, limit, GoStrings::toValidUtf8);
    }

    public void labelValues(Ctx c) throws BodyErrors.MaxBytesException {
        QueryForm form = QueryForm.of(c);
        MetricLookup lookup = lookup(c, form, false);
        int limit = limit(form);
        String name = EscapedName.decode(c.param("name"));
        answer(c, lookup, l -> promQuery.labelValues(l, name), limit, GoStrings::toValidUtf8);
    }

    public void metadata(Ctx c) throws BodyErrors.MaxBytesException {
        QueryForm form = QueryForm.of(c);
        int limit = limit(form);
        List<RegisteredMetric> registry = new ArrayList<>(registry(AuthContext.projectId(c), Interruption.after(PromQuery.TIMEOUT)));
        registry.sort(Comparator.comparing(RegisteredMetric::name, GoStrings::compare));
        Map<String, List<Metadata>> data = new TreeMap<>(GoStrings::compare);
        String only = form.get("metric");
        if (only.isEmpty()) {
            registry.stream().limit(limit == 0 ? Long.MAX_VALUE : limit).forEach(metric -> data.put(metric.name(), describe(metric)));
        } else {
            // The metric stored under the name asked for wins over one whose name only escapes to it, as in a query.
            registry.stream().filter(metric -> metric.name().equals(only)).findFirst()
                .or(() -> registry.stream().filter(metric -> MetricNames.matches(metric.name(), only)).findFirst())
                .ifPresent(metric -> data.put(only, describe(metric)));
        }
        succeed(c, data);
    }

    private static List<Metadata> describe(RegisteredMetric metric) {
        boolean isKnown = Set.of("counter", "gauge", "histogram").contains(metric.metricType());
        return List.of(new Metadata(isKnown ? metric.metricType() : "unknown", metric.description(), metric.unit()));
    }

    public static void buildInfo(Ctx c) {
        succeed(c, GoJson.h("version", VERSION, "revision", "traceway", "branch", "", "buildUser", "", "buildDate", "",
            "goVersion", "java" + Runtime.version()));
    }

    /** Exemplars of client metrics point at sessions, which a Prometheus client cannot open, so there are none. */
    public static void queryExemplars(Ctx c) {
        succeed(c, List.of());
    }

    public static void formatQuery(Ctx c) throws BodyErrors.MaxBytesException {
        QueryForm form = QueryForm.of(c);
        try {
            succeed(c, PromQuery.format(form.get("query")));
        } catch (QueryError e) {
            throw invalid("query", e.getMessage());
        }
    }
}
