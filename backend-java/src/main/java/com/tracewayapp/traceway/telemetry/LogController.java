package com.tracewayapp.traceway.telemetry;

import com.fasterxml.jackson.databind.JsonNode;
import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.Failed;
import com.tracewayapp.traceway.http.binding.GoType;
import com.tracewayapp.traceway.http.binding.Max;
import com.tracewayapp.traceway.http.binding.Min;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.json.IntSize;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.monitoring.TracedSpan;
import com.tracewayapp.traceway.projects.ProjectRepository;
import com.tracewayapp.traceway.telemetry.read.ChartBinning;
import com.tracewayapp.traceway.telemetry.read.Charts;
import com.tracewayapp.traceway.telemetry.read.DeadlineExceededException;
import com.tracewayapp.traceway.telemetry.read.ListedLog;
import com.tracewayapp.traceway.telemetry.read.LogHistogram;
import com.tracewayapp.traceway.telemetry.read.LogReads;
import com.tracewayapp.traceway.telemetry.read.LogSearch;
import com.tracewayapp.traceway.telemetry.read.Page;
import com.tracewayapp.traceway.telemetry.read.ReadDeadline;
import com.tracewayapp.traceway.telemetry.read.SortOrder;
import com.tracewayapp.traceway.util.GoStrings;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/** {@code log.controller.go}: the log list, its volume strip and the charts of an attribute. */
@Singleton
final class LogController {
    /** Unlike the list, which stops at a page, a chart reads every matching value. */
    private static final Duration CHART_TIMEOUT = Duration.ofSeconds(30);
    private static final int MAX_KEY_BYTES = 256;
    private static final Set<String> SCOPES = Set.of("resource", "scope", "log");
    private static final List<String> RETIRED_SELECTORS = List.of("distributedTraceId", "excludeTraceId");

    private final LogReads logReads;
    private final Db db;
    private final ProjectRepository projectRepository;

    @Inject
    LogController(LogReads logReads, Db db, ProjectRepository projectRepository) {
        this.logReads = logReads;
        this.db = db;
        this.projectRepository = projectRepository;
    }

    /** The selection every log request carries. */
    interface Filter {
        Instant fromDate();

        Instant toDate();

        String search();

        String searchType();

        int minSeverity();

        String serviceName();

        String traceId();

        boolean wholeTrace();

        String spanId();

        String scopeName();

        String body();

        List<LogSearch.Attribute> attributeFilters();
    }

    record LogPaginationParams(@GoType("int") @Min(1) long page, @Min(1) @Max(500) int pageSize) {}

    @GoType("controllers.request")
    record LogSearchRequest(Instant fromDate, Instant toDate, String search, String searchType, @IntSize(IntSize.Type.UINT8) int minSeverity,
                            String serviceName, String traceId, boolean wholeTrace, String spanId, String scopeName, String body,
                            List<LogSearch.Attribute> attributeFilters, String orderBy, String sortDirection,
                            LogPaginationParams pagination) implements Filter {
        LogSearchRequest {
            fromDate = Requests.orZero(fromDate);
            toDate = Requests.orZero(toDate);
            pagination = pagination == null ? new LogPaginationParams(0, 0) : pagination;
        }
    }

    @GoType("controllers.request")
    record LogHistogramRequest(Instant fromDate, Instant toDate, String search, String searchType,
                               @IntSize(IntSize.Type.UINT8) int minSeverity, String serviceName, String traceId, boolean wholeTrace,
                               String spanId, String scopeName, String body, List<LogSearch.Attribute> attributeFilters,
                               int maxBuckets) implements Filter {
        LogHistogramRequest {
            fromDate = Requests.orZero(fromDate);
            toDate = Requests.orZero(toDate);
        }
    }

    record AttributeRef(String scope, String key) {}

    @GoType("controllers.request")
    record LogAttributeChartRequest(Instant fromDate, Instant toDate, String search, String searchType,
                                    @IntSize(IntSize.Type.UINT8) int minSeverity, String serviceName, String traceId, boolean wholeTrace,
                                    String spanId, String scopeName, String body, List<LogSearch.Attribute> attributeFilters,
                                    AttributeRef attribute, int maxBuckets, int bins) implements Filter {
        LogAttributeChartRequest {
            fromDate = Requests.orZero(fromDate);
            toDate = Requests.orZero(toDate);
            attribute = attribute == null ? new AttributeRef("", "") : attribute;
        }
    }

    record Histogram(long intervalSeconds, long total, List<LogHistogram.Bucket> buckets) {}

    /** The body, or null after answering what is wrong with it. */
    private static <T> T bind(Ctx c, Class<T> type) {
        String retired = retiredSelector(c);
        if (retired == null) {
            return Requests.bind(c, type);
        }
        c.json(400, GoJson.error(retired + " is no longer supported; use traceId to select one trace"));
        return null;
    }

    private static String retiredSelector(Ctx c) {
        try {
            JsonNode body = GoJson.tree(c.body());
            return body == null ? null : RETIRED_SELECTORS.stream().filter(body::has).findFirst().orElse(null);
        } catch (IOException e) {
            return null;
        }
    }

    /** The selection of a request, or null after answering what is wrong with it. */
    private LogSearch search(Ctx c, Filter request) {
        String traceId = request.traceId();
        if (!traceId.isEmpty()) {
            traceId = OtelIds.normalize(traceId);
            if (!OtelIds.isTrace(traceId)) {
                c.json(400, GoJson.error("invalid traceId"));
                return null;
            }
        }
        String searchType = request.searchType().isEmpty() ? "body" : request.searchType();
        List<LogSearch.Attribute> attributes = request.attributeFilters() == null ? List.of() : request.attributeFilters();
        boolean narrowed = request.minSeverity() > 0 || !request.serviceName().isEmpty() || !traceId.isEmpty()
                || !request.spanId().isEmpty() || !request.scopeName().isEmpty() || !request.body().isEmpty()
                || !attributes.isEmpty();
        // Without another selector a search for text reads every body of the range.
        if (!request.search().isEmpty() && searchType.equals("body") && !narrowed
                && Duration.between(request.fromDate(), request.toDate()).compareTo(LogHistogram.UNSCOPED_BODY_SEARCH) > 0) {
            c.json(422, GoJson.error("Body search over more than 24 hours requires a filter (service, severity, trace, or"
                    + " attribute). Narrow the time range or add a filter to continue."));
            return null;
        }
        if (request.wholeTrace() && traceId.isEmpty()) {
            c.json(400, GoJson.error("wholeTrace requires a traceId"));
            return null;
        }
        List<UUID> projects = request.wholeTrace() ? TraceProject.readable(db, projectRepository, c).stream()
                .map(TraceProject::id).toList()
                : List.of(AuthContext.projectId(c));
        return new LogSearch(projects, request.fromDate(), request.toDate(), request.search(), searchType, request.minSeverity(),
                request.serviceName(), traceId, request.spanId(), request.scopeName(), request.body(), attributes.stream()
                        .filter(attribute -> attribute != null && !attribute.key().isEmpty() && !attribute.scope().isEmpty())
                        .toList());
    }

    void list(Ctx c) {
        LogSearchRequest request = bind(c, LogSearchRequest.class);
        LogSearch search = request == null ? null : search(c, request);
        if (search == null) {
            return;
        }
        Page.Request page = new Page.Request(request.pagination.page, request.pagination.pageSize);
        TracedSpan span = span("loading logs", search).set("logs.trace_filter", !request.traceId.isEmpty())
                .set("logs.body_search", !request.search.isEmpty() && search.searchType().equals("body"))
                .set("logs.page", page.number()).set("logs.page_size", page.size());
        Page<ListedLog> found = Failed.within(span, "error loading logs",
                () -> logReads.search(search, page, new SortOrder(request.orderBy, request.sortDirection)));
        c.json(200, Requests.answer(found, page));
    }

    private static TracedSpan span(String name, LogSearch search) {
        return Monitoring.startSpan(name).set("logs.range_seconds", Requests.seconds(search.from(), search.to()))
                .set("logs.attribute_filter_count", search.attributes().size());
    }

    void histogram(Ctx c) {
        LogHistogramRequest request = bind(c, LogHistogramRequest.class);
        LogSearch search = request == null || !isOrdered(c, request) ? null : search(c, request);
        if (search == null) {
            return;
        }
        long step = LogHistogram.step(request.fromDate, request.toDate, LogHistogram.buckets(request.maxBuckets));
        TracedSpan span = span("loading log histogram", search).set("logs.histogram_step_seconds", step);
        List<LogHistogram.Bucket> buckets = LogHistogram.lay(request.fromDate, request.toDate, step,
                Failed.within(span, "error loading log histogram", () -> logReads.histogram(search, step)));
        c.json(200, new Histogram(step, buckets.stream().mapToLong(LogHistogram.Bucket::total).sum(), buckets));
    }

    private static boolean isOrdered(Ctx c, Filter request) {
        if (!request.toDate().isBefore(request.fromDate())) {
            return true;
        }
        c.json(422, GoJson.error("toDate must not be before fromDate"));
        return false;
    }

    /** What a chart request is about, or null after answering what is wrong with it. */
    private LogSearch.Charted charted(Ctx c, LogAttributeChartRequest request) {
        if (request == null || !isOrdered(c, request)) {
            return null;
        }
        AttributeRef attribute = request.attribute;
        String problem = !SCOPES.contains(attribute.scope) ? "attribute.scope must be resource, scope or log"
                : attribute.key.isEmpty() ? "attribute.key is required"
                : GoStrings.utf8Length(attribute.key) > MAX_KEY_BYTES ? "attribute.key must be at most " + MAX_KEY_BYTES + " bytes"
                : null;
        if (problem != null) {
            c.json(422, GoJson.error(problem));
            return null;
        }
        LogSearch search = search(c, request);
        return search == null ? null : new LogSearch.Charted(search, attribute.scope, attribute.key);
    }

    private static <T> void answerChart(Ctx c, TracedSpan span, Supplier<T> chart) {
        T answer;
        try {
            answer = Failed.within(span, "error charting log attribute", () -> ReadDeadline.within(CHART_TIMEOUT, chart::get));
        } catch (DeadlineExceededException e) {
            c.json(504, GoJson.error("Charting this attribute took too long. Narrow the time range or add a filter."));
            return;
        }
        c.json(200, answer);
    }

    void attributeSeries(Ctx c) {
        LogAttributeChartRequest request = bind(c, LogAttributeChartRequest.class);
        LogSearch.Charted charted = charted(c, request);
        if (charted != null) {
            long step = LogHistogram.step(request.fromDate, request.toDate, LogHistogram.buckets(request.maxBuckets));
            TracedSpan span = span("charting log attribute", charted.search()).set("logs.chart_step_seconds", step);
            answerChart(c, span, () -> Charts.series(logReads, charted, step));
        }
    }

    void attributeDistribution(Ctx c) {
        LogAttributeChartRequest request = bind(c, LogAttributeChartRequest.class);
        LogSearch.Charted charted = charted(c, request);
        if (charted != null) {
            answerChart(c, span("charting log attribute distribution", charted.search()),
                    () -> Charts.distribution(logReads, charted, ChartBinning.bins(request.bins), false));
        }
    }
}
