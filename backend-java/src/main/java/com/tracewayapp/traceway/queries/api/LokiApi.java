package com.tracewayapp.traceway.queries.api;

import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.http.BodyErrors;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.Handler;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.monitoring.TracedSpan;
import com.tracewayapp.traceway.queries.QueryError;
import com.tracewayapp.traceway.queries.logquery.DetectedField;
import com.tracewayapp.traceway.queries.logquery.LogLookup;
import com.tracewayapp.traceway.queries.logquery.LogMetrics;
import com.tracewayapp.traceway.queries.logquery.LogQuery;
import com.tracewayapp.traceway.queries.logquery.LogStats;
import com.tracewayapp.traceway.queries.logquery.LoggedLines;
import com.tracewayapp.traceway.queries.logquery.LogqlQuery;
import com.tracewayapp.traceway.queries.logquery.LogsRequest;
import com.tracewayapp.traceway.queries.logquery.LogsResult;
import com.tracewayapp.traceway.queries.logquery.MetricQuery;
import com.tracewayapp.traceway.queries.logquery.MetricRequest;
import com.tracewayapp.traceway.queries.promql.engine.Interruption;
import com.tracewayapp.traceway.queries.promql.engine.QueryValue;
import com.tracewayapp.traceway.queries.promql.labels.Labels;
import com.tracewayapp.traceway.queries.promql.labels.LabelsBuilder;
import com.tracewayapp.traceway.queries.promql.labels.Matcher;
import com.tracewayapp.traceway.queries.text.GoDuration;
import com.tracewayapp.traceway.queries.text.GoStrings;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

/**
 * The read side of Grafana Loki's HTTP API over one project's logs, so that Grafana and other LogQL clients can use
 * Traceway as a Loki data source at {@code /api/loki/<projectId>}.
 */
@Singleton
public final class LokiApi {
    /** The release whose API this follows. Grafana reads it to decide which features to offer. */
    private static final String VERSION = "3.4.0";
    private static final Duration DEFAULT_LOOKUP_RANGE = Duration.ofHours(6);
    private static final Duration DEFAULT_QUERY_RANGE = Duration.ofHours(1);
    /** The flag with which a client asks for metadata and parsed labels apart from the stream labels. */
    private static final String CATEGORIZE = "categorize-labels";
    private static final int CLIENT_CLOSED_REQUEST = 499;

    private final LogQuery logQuery;

    @Inject
    LokiApi(LogQuery logQuery) {
        this.logQuery = logQuery;
    }

    private record Response(String status, Object data) {}

    /** Grafana reads the response as a stream and picks how to parse the result from the flags it has seen by then. */
    private record QueryData(@OmitEmpty List<String> encodingFlags, String resultType, Object result, Stats stats) {}

    private record Stats(Summary summary) {
        private static Stats of(LogStats stats, int returned) {
            double seconds = GoDuration.seconds(stats.duration().toNanos());
            long bytesPerSecond = seconds > 0 ? (long) (stats.bytes() / seconds) : 0;
            long linesPerSecond = seconds > 0 ? (long) (stats.lines() / seconds) : 0;
            return new Stats(new Summary(bytesPerSecond, linesPerSecond, stats.bytes(), stats.lines(), seconds, returned));
        }
    }

    private record Summary(
        long bytesProcessedPerSecond, long linesProcessedPerSecond, long totalBytesProcessed, long totalLinesProcessed,
        double execTime, int totalEntriesReturned
    ) {}

    private record Stream(Map<String, String> stream, List<List<Object>> values) {}

    private record EntryLabels(@OmitEmpty Map<String, String> structuredMetadata, @OmitEmpty Map<String, String> parsed) {}

    /** Answers what a handler throws as Loki does, with the message as plain text. */
    public static Handler answering(Handler handler) {
        return c -> {
            try {
                handler.handle(c);
            } catch (QueryError e) {
                fail(c, e);
            } catch (BodyErrors.MaxBytesException e) {
                c.string(413, "the request body is too large");
            }
        };
    }

    private static void fail(Ctx c, QueryError e) {
        switch (e.type()) {
            case BAD_DATA, EXECUTION -> c.string(400, e.getMessage());
            case TIMEOUT -> c.string(504, e.getMessage());
            case CANCELED -> c.string(CLIENT_CLOSED_REQUEST, e.getMessage());
            case INTERNAL -> {
                c.error(new IllegalStateException("loki API: " + e.getMessage(), e));
                c.string(500, "the logs could not be read");
            }
        }
    }

    private static void succeed(Ctx c, Object data) {
        c.json(200, new Response("success", data));
    }

    private static Instant time(QueryForm form, String parameter, Instant fallback) {
        if (form.get(parameter).isEmpty()) {
            return fallback;
        }
        try {
            return Parameters.lokiTime(form.get(parameter));
        } catch (QueryError e) {
            throw QueryError.badData("invalid " + parameter + ": " + e.getMessage());
        }
    }

    /** A duration that may not be negative, null without one. */
    private static Duration duration(QueryForm form, String parameter) {
        String text = form.get(parameter);
        if (text.isEmpty()) {
            return null;
        }
        try {
            Duration duration = Parameters.duration(text);
            if (!duration.isNegative()) {
                return duration;
            }
        } catch (QueryError e) {
            // Answered like a negative one.
        }
        throw QueryError.badData("invalid " + parameter + ": " + text);
    }

    private record Range(Instant start, Instant end) {
        private static Range of(QueryForm form, Duration defaultRange) {
            Instant end = time(form, "end", Instant.now());
            Duration since = form.get("start").isEmpty() ? duration(form, "since") : null;
            Instant start = time(form, "start", end.minus(since == null ? defaultRange : since));
            if (end.isBefore(start)) {
                throw QueryError.badData("the end timestamp must not be before the start time");
            }
            if (!Parameters.fitsNanos(start.minusNanos(1))) {
                throw QueryError.badData("start outside nanosecond range");
            }
            return new Range(start, end);
        }

        private Duration length() {
            return Duration.between(start, end);
        }
    }

    private static LogqlQuery parse(QueryForm form) {
        String text = form.get("query");
        if (com.tracewayapp.traceway.util.GoStrings.trimSpace(text).isEmpty()) {
            throw QueryError.badData("query parameter is required");
        }
        return LogQuery.parse(text);
    }

    public void query(Ctx c) throws BodyErrors.MaxBytesException {
        QueryForm form = QueryForm.of(c);
        Instant at = time(form, "time", Instant.now());
        switch (parse(form)) {
            case LoggedLines _ -> throw QueryError.badData("log queries are not supported as an instant query type, please change your"
                + " query to a range query type");
            case MetricQuery metric -> measure(c, new MetricRequest(AuthContext.projectId(c), metric, form.get("query"), at, at, null,
                Map.of(), Interruption.after(LogQuery.TIMEOUT)));
        }
    }

    public void queryRange(Ctx c) throws BodyErrors.MaxBytesException {
        QueryForm form = QueryForm.of(c);
        Range range = Range.of(form, DEFAULT_QUERY_RANGE);
        if (range.length().compareTo(LogQuery.MAX_RANGE) > 0) {
            throw QueryError.badData("the query time range exceeds the limit (query length: " + format(range.length()) + ", limit: "
                + format(LogQuery.MAX_RANGE) + ")");
        }
        switch (parse(form)) {
            case LoggedLines lines -> search(c, form, lines, range);
            case MetricQuery metric -> measure(c, new MetricRequest(AuthContext.projectId(c), metric, form.get("query"), range.start,
                range.end, step(form, range), Map.of(), Interruption.after(LogQuery.TIMEOUT)));
        }
    }

    /** Go's Duration ends after about 292 years. */
    private static String format(Duration duration) {
        boolean fits = duration.compareTo(Duration.ofNanos(Long.MAX_VALUE)) < 0;
        return GoDuration.format(fits ? duration.toNanos() : Long.MAX_VALUE);
    }

    private static Duration step(QueryForm form, Range range) {
        if (form.get("step").isEmpty()) {
            // As Loki: about 250 points, in whole seconds.
            return Duration.ofSeconds(Math.max(1, range.length().dividedBy(250).toSeconds()));
        }
        Duration step;
        try {
            step = Parameters.duration(form.get("step"));
        } catch (QueryError e) {
            throw QueryError.badData("invalid step: " + e.getMessage());
        }
        if (!step.isPositive()) {
            throw QueryError.badData("zero or negative query resolution step widths are not accepted. Try a positive integer");
        }
        if (step.compareTo(Duration.ofMillis(1)) < 0) {
            throw QueryError.badData("the query resolution step must be at least 1ms");
        }
        return step;
    }

    private static int limit(QueryForm form) {
        if (form.get("limit").isEmpty()) {
            return LogQuery.DEFAULT_LIMIT;
        }
        Long limit = GoStrings.tryParseLong(form.get("limit"));
        if (limit == null || limit <= 0) {
            throw QueryError.badData("limit must be a positive number");
        }
        if (limit > LogQuery.MAX_LIMIT) {
            throw QueryError.badData("max entries limit per query exceeded, limit > max_entries_limit_per_query (" + limit + " > "
                + LogQuery.MAX_LIMIT + ")");
        }
        return limit.intValue();
    }

    private static boolean isForward(QueryForm form) {
        return switch (form.get("direction").toLowerCase(Locale.ROOT)) {
            case "", "backward" -> false;
            case "forward" -> true;
            default -> throw QueryError.badData("invalid direction " + GoStrings.quote(form.get("direction"))
                + ": must be forward or backward");
        };
    }

    private void search(Ctx c, QueryForm form, LoggedLines query, Range range) {
        int limit = limit(form);
        boolean forward = isForward(form);
        Duration interval = duration(form, "interval");
        UUID projectId = AuthContext.projectId(c);
        LogsResult result;
        try (TracedSpan _ = Monitoring.startSpan("logql log query")) {
            LogsRequest request = new LogsRequest(projectId, query, range.start, range.end, limit, interval, forward,
                Interruption.after(LogQuery.TIMEOUT));
            result = ClientWatch.during(c::clientGone, request.interruption(), () -> logQuery.search(request));
        }
        boolean categorize = Arrays.stream(c.header("X-Loki-Response-Encoding-Flags").split(","))
            .anyMatch(flag -> com.tracewayapp.traceway.util.GoStrings.trimSpace(flag).equals(CATEGORIZE));
        Map<Labels, Stream> streams = new LinkedHashMap<>();
        for (LogsResult.Entry entry : result.entries()) {
            Labels key = categorize ? entry.stream() : merged(entry);
            List<Object> value = new ArrayList<>(List.of(Long.toString(entry.nanos()), GoStrings.toValidUtf8(entry.line())));
            // Grafana reads a third element of every categorized line, whether or not there are labels in it.
            if (categorize) {
                value.add(new EntryLabels(ResultJson.object(entry.metadata()), ResultJson.object(entry.parsed())));
            }
            streams.computeIfAbsent(key, labels -> new Stream(ResultJson.object(labels), new ArrayList<>())).values.add(value);
        }
        succeed(c, new QueryData(categorize ? List.of(CATEGORIZE) : null, "streams", List.copyOf(streams.values()),
            Stats.of(result.stats(), result.entries().size())));
    }

    private static Labels merged(LogsResult.Entry entry) {
        LabelsBuilder merged = new LabelsBuilder(entry.stream());
        entry.metadata().forEach(label -> merged.set(label.name(), label.value()));
        entry.parsed().forEach(label -> merged.set(label.name(), label.value()));
        return merged.build();
    }

    private void measure(Ctx c, MetricRequest request) {
        LogMetrics metrics;
        try (TracedSpan _ = Monitoring.startSpan("logql metric query")) {
            metrics = ClientWatch.during(c::clientGone, request.interruption(), () -> logQuery.measure(request));
        }
        QueryValue value = metrics.result().value();
        int returned = switch (value) {
            case QueryValue.Matrix matrix -> matrix.series().size();
            case QueryValue.Vector vector -> vector.samples().size();
            default -> 0;
        };
        succeed(c, new QueryData(null, value.type().toString(), new ResultJson(value), Stats.of(metrics.stats(), returned)));
    }

    /** Answers a lookup of the lines that the selectors of the named parameters pick. */
    private static <T> T look(Ctx c, Function<LogLookup, T> read, String... selectorParameters) throws BodyErrors.MaxBytesException {
        LogLookup lookup = lookup(c, selectorParameters);
        return ClientWatch.during(c::clientGone, lookup.interruption(), () -> read.apply(lookup));
    }

    private static LogLookup lookup(Ctx c, String... selectorParameters) throws BodyErrors.MaxBytesException {
        QueryForm form = QueryForm.of(c);
        Range range = Range.of(form, DEFAULT_LOOKUP_RANGE);
        Instant earliest = range.end.minus(LogQuery.MAX_RANGE);
        long count = Arrays.stream(selectorParameters).mapToLong(parameter -> form.all(parameter).size()).sum();
        if (count > LogQuery.MAX_SELECTORS) {
            throw QueryError.badData(count + " selectors were sent; send at most " + LogQuery.MAX_SELECTORS);
        }
        List<List<Matcher>> selectors = new ArrayList<>();
        for (String parameter : selectorParameters) {
            for (String selector : form.all(parameter)) {
                try {
                    List<Matcher> matchers = LogQuery.parseSelector(selector);
                    if (!matchers.isEmpty()) {
                        selectors.add(matchers);
                    }
                } catch (QueryError e) {
                    throw QueryError.badData("invalid " + parameter + ": " + e.getMessage());
                }
            }
        }
        return new LogLookup(AuthContext.projectId(c), selectors, range.start.isBefore(earliest) ? earliest : range.start, range.end,
            Interruption.after(LogQuery.TIMEOUT));
    }

    public void labels(Ctx c) throws BodyErrors.MaxBytesException {
        succeed(c, valid(look(c, logQuery::labelNames, "query")));
    }

    public void labelValues(Ctx c) throws BodyErrors.MaxBytesException {
        String name = c.param("name");
        succeed(c, valid(look(c, lookup -> logQuery.labelValues(lookup, name), "query")));
    }

    private static List<String> valid(List<String> texts) {
        return texts.stream().map(GoStrings::toValidUtf8).toList();
    }

    public void series(Ctx c) throws BodyErrors.MaxBytesException {
        succeed(c, look(c, logQuery::series, "match[]", "match").stream().map(ResultJson::object).toList());
    }

    /** Estimates what a query reads, which Grafana shows before running it. */
    public void indexStats(Ctx c) throws BodyErrors.MaxBytesException {
        c.json(200, look(c, logQuery::estimate, "query"));
    }

    public void detectedFields(Ctx c) throws BodyErrors.MaxBytesException {
        List<DetectedField> fields = look(c, logQuery::detectedFields, "query");
        c.json(200, GoJson.h("fields", fields, "limit", fields.size()));
    }

    /*
     * Detected labels, patterns and volumes serve Grafana's Logs Drilldown app, which Traceway does not support. An empty
     * answer keeps Explore working.
     */

    public static void detectedLabels(Ctx c) {
        c.json(200, GoJson.h("detectedLabels", List.of()));
    }

    public static void patterns(Ctx c) {
        c.json(200, GoJson.h("status", "success", "data", List.of()));
    }

    public static void volume(Ctx c) {
        succeed(c, new QueryData(null, "vector", List.of(), Stats.of(new LogStats(0, 0, Duration.ZERO), 0)));
    }

    public static void volumeRange(Ctx c) {
        succeed(c, new QueryData(null, "matrix", List.of(), Stats.of(new LogStats(0, 0, Duration.ZERO), 0)));
    }

    public static void buildInfo(Ctx c) {
        c.json(200, GoJson.h("version", VERSION, "revision", "traceway", "branch", "", "buildUser", "", "buildDate", "",
            "goVersion", ""));
    }
}
