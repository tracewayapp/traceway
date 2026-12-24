package com.tracewayapp.traceway.telemetry;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.google.protobuf.InvalidProtocolBufferException;
import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.Failed;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.json.IntSize;
import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.monitoring.TracedSpan;
import com.tracewayapp.traceway.projects.ProjectRepository;
import com.tracewayapp.traceway.telemetry.read.ChartBinning;
import com.tracewayapp.traceway.telemetry.read.Charts;
import com.tracewayapp.traceway.telemetry.read.DeadlineExceededException;
import com.tracewayapp.traceway.telemetry.read.GraphStatus;
import com.tracewayapp.traceway.telemetry.read.LogHistogram;
import com.tracewayapp.traceway.telemetry.read.Page;
import com.tracewayapp.traceway.telemetry.read.ReadDeadline;
import com.tracewayapp.traceway.telemetry.read.Span;
import com.tracewayapp.traceway.telemetry.read.SpanAttributes;
import com.tracewayapp.traceway.telemetry.read.SpanGraph;
import com.tracewayapp.traceway.telemetry.read.SpanGraphs;
import com.tracewayapp.traceway.telemetry.read.SpanLookup;
import com.tracewayapp.traceway.telemetry.read.SpanReads;
import com.tracewayapp.traceway.telemetry.read.SpanSearch;
import com.tracewayapp.traceway.telemetry.read.TelemetryReadException;
import com.tracewayapp.traceway.telemetry.read.Window;
import com.tracewayapp.traceway.util.GoStrings;
import com.tracewayapp.traceway.util.Pagination;
import io.opentelemetry.proto.collector.trace.v1.ExportTraceServiceRequest;
import io.opentelemetry.proto.trace.v1.ResourceSpans;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/** {@code span_explorer.controller.go}, {@code otel_span.controller.go}. */
@Singleton
final class SpanController {
    /** A search reads every span of the project in the range, and there is no larger table. */
    private static final Duration MAX_RANGE = Duration.ofDays(31).plusMinutes(5);
    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final String TOO_SLOW = "The search took too long. Narrow the time range or add a filter.";
    private static final double MILLIS = 1_000_000;
    private static final double MAX_DURATION_MS = Long.MAX_VALUE / MILLIS;
    private static final int MAX_KEY_BYTES = 256;

    private final SpanReads spanReads;
    private final Db db;
    private final ProjectRepository projectRepository;
    private final SpanGraphs spanGraphs;

    @Inject
    SpanController(SpanReads spanReads, Db db, ProjectRepository projectRepository, SpanGraphs spanGraphs) {
        this.spanReads = spanReads;
        this.db = db;
        this.projectRepository = projectRepository;
        this.spanGraphs = spanGraphs;
    }

    /** The selection the search and its charts share. */
    interface Filter {
        Instant fromDate();

        Instant toDate();

        String serviceName();

        String name();

        String traceId();

        Integer kind();

        Integer status();

        double minDurationMs();

        double maxDurationMs();

        List<SpanSearch.Attribute> attributeFilters();
    }

    record SpanSearchRequest(Instant fromDate, Instant toDate, String serviceName, String name, String traceId,
                             @IntSize(IntSize.Type.INT32) Integer kind, @IntSize(IntSize.Type.INT32) Integer status,
                             double minDurationMs, double maxDurationMs,
                             List<SpanSearch.Attribute> attributeFilters, String orderBy, Pagination.Body pagination)
            implements Filter {
        SpanSearchRequest {
            fromDate = Requests.orZero(fromDate);
            toDate = Requests.orZero(toDate);
            pagination = Requests.orInvalid(pagination);
        }
    }

    /** Charts the duration in milliseconds, or the numbers of an attribute. */
    record SpanChartRequest(Instant fromDate, Instant toDate, String serviceName, String name, String traceId,
                            @IntSize(IntSize.Type.INT32) Integer kind, @IntSize(IntSize.Type.INT32) Integer status,
                            double minDurationMs, double maxDurationMs,
                            List<SpanSearch.Attribute> attributeFilters, String attribute, int maxBuckets, int bins)
            implements Filter {
        SpanChartRequest {
            fromDate = Requests.orZero(fromDate);
            toDate = Requests.orZero(toDate);
        }
    }

    record SearchResponse(List<Span> data, Pagination.Info pagination, List<String> services) {}

    /** @param projects every project that holds spans of the trace */
    record TraceResponse(GraphStatus spanGraphStatus, List<Span> spans, List<TraceProject> projects) {}

    record AttributesResponse(@JsonInclude Map<String, String> attributes, @OmitEmpty boolean attributesOmitted) {}

    private static final class InvalidSearchException extends Exception {
        InvalidSearchException(String message) {
            super(message);
        }
    }

    private static void require(boolean holds, String message) throws InvalidSearchException {
        if (!holds) {
            throw new InvalidSearchException(message);
        }
    }

    private static SpanSearch search(UUID projectId, Filter request) throws InvalidSearchException {
        Instant from = request.fromDate();
        Instant to = request.toDate();
        String traceId = OtelIds.normalize(request.traceId());
        Integer kind = request.kind();
        Integer status = request.status();
        double min = request.minDurationMs();
        double max = request.maxDurationMs();
        List<SpanSearch.Attribute> attributes = request.attributeFilters() == null ? List.of() : request.attributeFilters();
        require(!from.equals(Requests.ZERO_TIME) && !to.equals(Requests.ZERO_TIME), "A time range is required.");
        require(!to.isBefore(from), "The time range ends before it starts.");
        require(Duration.between(from, to).compareTo(MAX_RANGE) <= 0, "Span search covers at most 31 days. Narrow the time range.");
        require(traceId.isEmpty() || OtelIds.isTrace(traceId), "A trace ID is 32 hexadecimal characters.");
        require((kind == null || kind >= 0 && kind <= 5) && (status == null || status >= 0 && status <= 2),
                "Unknown span kind or status.");
        require(attributes.size() <= SpanSearch.MAX_ATTRIBUTES, "Too many attribute filters.");
        require(min >= 0 && max >= 0 && min < MAX_DURATION_MS && max < MAX_DURATION_MS,
                "Duration limits must be non-negative and fit within 292 years.");
        require(max == 0 || min <= max, "The maximum duration must be at least the minimum duration.");
        attributes = attributes.stream().filter(attribute -> attribute != null && !attribute.key().isEmpty()).toList();
        for (SpanSearch.Attribute attribute : attributes) {
            requireKey(attribute.key());
            // A ClickHouse map answers '' for a key it lacks: an empty value would match every span without the attribute there.
            require(attribute.exists() || !attribute.value().isEmpty(),
                    "An attribute filter needs a value. To find spans without an attribute, filter on the key not existing.");
        }
        return new SpanSearch(projectId, from, to, request.serviceName(), request.name(), traceId, kind, status,
                (long) (min * MILLIS), (long) (max * MILLIS), attributes);
    }

    /** The JSON paths of SQLite and DuckDB cannot quote these. */
    private static void requireKey(String key) throws InvalidSearchException {
        require(!key.contains("\"") && !key.contains("\\") && GoStrings.utf8Length(key) <= MAX_KEY_BYTES,
                "Attribute keys cannot contain quotes or backslashes.");
    }

    /** Runs the reads of a search within its time, or answers that it took too long and returns null. */
    private static <T> T limited(Ctx c, Supplier<T> reads) {
        try {
            return ReadDeadline.within(TIMEOUT, reads::get);
        } catch (DeadlineExceededException e) {
            c.json(422, GoJson.error(TOO_SLOW));
            return null;
        }
    }

    /** One step of {@link #limited}; the limits of the store count as the deadline. */
    private <T> T within(TracedSpan span, String what, Supplier<T> read) {
        return Failed.within(span, what, () -> {
            try {
                return read.get();
            } catch (TelemetryReadException e) {
                throw spanReads.isReadLimit(e) ? new DeadlineExceededException(e) : e;
            }
        });
    }

    void search(Ctx c) {
        SpanSearchRequest request = Requests.bind(c, SpanSearchRequest.class);
        if (request == null) {
            return;
        }
        SpanSearch search;
        try {
            search = search(AuthContext.projectId(c), request);
        } catch (InvalidSearchException e) {
            c.json(422, GoJson.error(e.getMessage()));
            return;
        }
        Page.Request page = Requests.page(request.pagination);
        SearchResponse response = limited(c, () -> {
            Page<Span> found = find(search, request.orderBy, page);
            return new SearchResponse(found.rows(), Requests.pagination(page, found.total()), services(c, search));
        });
        if (response != null) {
            c.json(200, response);
        }
    }

    private Page<Span> find(SpanSearch search, String orderBy, Page.Request page) {
        TracedSpan span = span("searching spans", search).set("spans.order_by", orderBy).set("spans.page", page.number())
                .set("spans.page_size", page.size());
        return within(span, "error searching spans", () -> {
            try {
                Page<Span> found = spanReads.search(search, orderBy, page);
                span.set("spans.total", found.total());
                return found;
            } catch (DeadlineExceededException e) {
                span.set("spans.read_limit_hit", true);
                throw e;
            } catch (TelemetryReadException e) {
                span.set("spans.read_limit_hit", spanReads.isReadLimit(e));
                throw e;
            }
        });
    }

    private static TracedSpan span(String name, SpanSearch search) {
        return Monitoring.startSpan(name).set("spans.range_seconds", Requests.seconds(search.from(), search.to()))
                .set("spans.name_filter", !search.name().isEmpty()).set("spans.service_filter", !search.service().isEmpty())
                .set("spans.trace_filter", !search.traceId().isEmpty()).set("spans.kind_filter", search.kind() != null)
                .set("spans.status_filter", search.status() != null)
                .set("spans.duration_filter", search.minDuration() > 0 || search.maxDuration() > 0)
                .set("spans.attribute_filter_count", search.attributes().size());
    }

    private static TracedSpan span(String name, SpanReads.Charted charted) {
        return span(name, charted.search()).set("spans.chart_attribute", !charted.attribute().isEmpty());
    }

    /** Only fills a menu, so the spans are answered without it when it fails. */
    private List<String> services(Ctx c, SpanSearch search) {
        try {
            return spanReads.services(new Window(search.projectId(), search.from(), search.to()));
        } catch (DeadlineExceededException e) {
            return List.of();
        } catch (TelemetryReadException e) {
            if (!spanReads.isReadLimit(e)) {
                c.error(e);
            }
            return List.of();
        }
    }

    private static SpanReads.Charted charted(Ctx c, SpanChartRequest request) {
        if (request == null) {
            return null;
        }
        try {
            SpanSearch search = search(AuthContext.projectId(c), request);
            requireKey(request.attribute);
            return new SpanReads.Charted(search, request.attribute);
        } catch (InvalidSearchException e) {
            c.json(422, GoJson.error(e.getMessage()));
            return null;
        }
    }

    void series(Ctx c) {
        SpanChartRequest request = Requests.bind(c, SpanChartRequest.class);
        SpanReads.Charted charted = charted(c, request);
        if (charted == null) {
            return;
        }
        long step = LogHistogram.step(request.fromDate, request.toDate, LogHistogram.buckets(request.maxBuckets));
        TracedSpan span = span("charting spans", charted).set("spans.chart_step_seconds", step);
        Charts.Series series = limited(c, () -> within(span, "error charting spans",
                () -> Charts.series(spanReads, charted, step)));
        if (series != null) {
            c.json(200, series);
        }
    }

    void distribution(Ctx c) {
        SpanChartRequest request = Requests.bind(c, SpanChartRequest.class);
        SpanReads.Charted charted = charted(c, request);
        if (charted == null) {
            return;
        }
        TracedSpan span = span("charting span distribution", charted);
        Charts.Distribution distribution = limited(c, () -> within(span, "error charting spans",
                () -> Charts.distribution(spanReads, charted, ChartBinning.bins(request.bins),
                        request.attribute.isEmpty())));
        if (distribution != null) {
            c.json(200, distribution);
        }
    }

    void trace(Ctx c) {
        String traceId = GoStrings.toLower(c.param("traceId"));
        Instant at = Requests.time(c.query("at"));
        if (!OtelIds.isTrace(traceId) || at == null) {
            c.json(400, GoJson.error("A trace needs a 32 character hexadecimal ID and an RFC 3339 `at` time."));
            return;
        }
        List<TraceProject> readable = TraceProject.readable(db, projectRepository, c);
        SpanGraph graph = Failed.within("loading trace spans", "error loading trace spans", () -> spanGraphs.trace(
                readable.stream().map(project -> SpanLookup.trace(project.id(), traceId, at)).toList()));
        if (graph.spans().isEmpty() && graph.status().state().equals(GraphStatus.COMPLETE)) {
            c.json(404, GoJson.error("Trace not found"));
            return;
        }
        Set<UUID> holding = graph.spans().stream().map(Span::projectId).collect(Collectors.toSet());
        c.json(200, new TraceResponse(graph.status(), graph.spans(),
                readable.stream().filter(project -> holding.contains(project.id())).toList()));
    }

    void attributes(Ctx c) {
        String traceId = GoStrings.toLower(c.param("traceId"));
        String spanId = GoStrings.toLower(c.param("spanId"));
        Instant at = Requests.time(c.query("at"));
        if (!OtelIds.isTrace(traceId) || !OtelIds.isSpan(spanId) || at == null) {
            c.json(400, GoJson.error("Span attributes need a 32 character trace ID, a 16 or 32 character span ID and an RFC 3339"
                    + " `at` time."));
            return;
        }
        Optional<SpanAttributes> found =
                spanGraphs.attributes(SpanLookup.under(AuthContext.projectId(c), traceId, spanId, at));
        if (found.isEmpty()) {
            c.json(404, GoJson.error("Span not found"));
            return;
        }
        Map<String, String> values = found.get().values();
        c.json(200, new AttributesResponse(values == null ? Map.of() : values, found.get().omitted() != null));
    }

    /** One span as the OTLP request it could have arrived in. */
    void otlp(Ctx c) throws InvalidProtocolBufferException {
        String traceId = GoStrings.toLower(c.param("traceId"));
        String spanId = GoStrings.toLower(c.param("spanId"));
        if (!OtelIds.isTrace(traceId) || !OtelIds.isSpan(spanId)) {
            c.json(400, GoJson.error("Invalid OTLP trace/span ID"));
            return;
        }
        Instant at = Requests.time(c.query("at"));
        if (at == null) {
            c.json(400, GoJson.error("An RFC 3339 `at` time is required: span reads are held to 24 hours either side of it"));
            return;
        }
        Optional<byte[]> stored = spanReads.otlp(AuthContext.projectId(c), traceId, spanId, at);
        if (stored.isEmpty() || stored.get().length == 0) {
            c.json(404, GoJson.error("Span not found"));
            return;
        }
        c.data(200, "application/x-protobuf", ExportTraceServiceRequest.newBuilder()
                .addResourceSpans(ResourceSpans.parseFrom(stored.get())).build().toByteArray());
    }
}
