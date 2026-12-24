package com.tracewayapp.traceway.telemetry;

import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.binding.Max;
import com.tracewayapp.traceway.http.binding.Min;
import com.tracewayapp.traceway.http.binding.Required;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.json.IntSize;
import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.telemetry.model.Endpoint;
import com.tracewayapp.traceway.telemetry.read.AttributeFilter;
import com.tracewayapp.traceway.telemetry.read.EndpointReads;
import com.tracewayapp.traceway.telemetry.read.GraphStatus;
import com.tracewayapp.traceway.telemetry.read.Loading;
import com.tracewayapp.traceway.telemetry.read.NameFilter;
import com.tracewayapp.traceway.telemetry.read.Page;
import com.tracewayapp.traceway.telemetry.read.SortOrder;
import com.tracewayapp.traceway.telemetry.read.Span;
import com.tracewayapp.traceway.telemetry.read.SpanGraph;
import com.tracewayapp.traceway.telemetry.read.SpanGraphs;
import com.tracewayapp.traceway.telemetry.read.SpanLookup;
import com.tracewayapp.traceway.telemetry.read.TelemetryReadException;
import com.tracewayapp.traceway.telemetry.read.Window;
import com.tracewayapp.traceway.util.Pagination;
import com.tracewayapp.traceway.util.Uuids;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** {@code endpoint.controller.go}, {@code endpoint_detail.controller.go}. */
final class EndpointController {
    private EndpointController() {}

    private static final Set<String> METHODS =
            Set.of("", "GET", "HEAD", "POST", "PUT", "DELETE", "CONNECT", "OPTIONS", "TRACE", "PATCH");
    private static final Set<String> CHART_METRICS = Set.of("total_time", "p50", "p95", "p99");
    private static final int DEFAULT_CHART_INTERVAL = 5;

    record EndpointSearchRequest(Instant fromDate, Instant toDate, String orderBy, String sortDirection, Pagination.Body pagination,
                                 String search, String rootFilter, String methodFilter) {
        EndpointSearchRequest {
            fromDate = Requests.orZero(fromDate);
            toDate = Requests.orZero(toDate);
            pagination = Requests.orInvalid(pagination);
        }
    }

    record EndpointInstancesRequest(Instant fromDate, Instant toDate, String orderBy, String sortDirection, String search,
                                    List<AttributeFilter> attributeFilters, Pagination.Body pagination) {
        EndpointInstancesRequest {
            fromDate = Requests.orZero(fromDate);
            toDate = Requests.orZero(toDate);
            pagination = Requests.orInvalid(pagination);
        }
    }

    record EndpointStackedChartRequest(Instant fromDate, Instant toDate, String metricType, int intervalMinutes, String search,
                                       String rootFilter, String methodFilter) {
        EndpointStackedChartRequest {
            fromDate = Requests.orZero(fromDate);
            toDate = Requests.orZero(toDate);
        }
    }

    record SetSlowEndpointRequest(@Required String endpoint, @IntSize(IntSize.Type.UINT32) long offsetMs, String reason) {}

    record Instances(List<Endpoint> data, EndpointReads.DetailStats stats, Pagination.Info pagination) {}

    record Detail(Endpoint endpoint, GraphStatus spanGraphStatus, List<Span> spans, boolean hasSpans,
                  @OmitEmpty OccurrenceErrors.ThrownException exception, List<OccurrenceErrors.Message> messages) {}

    /** The filter in upper case, or null after answering that it is not a method. */
    private static String method(Ctx c, String filter) {
        String method = filter.toUpperCase(Locale.ROOT);
        if (METHODS.contains(method)) {
            return method;
        }
        c.json(422, GoJson.error("methodFilter must be an HTTP method such as GET or POST"));
        return null;
    }

    static void list(Ctx c) {
        EndpointSearchRequest request = Requests.bind(c, EndpointSearchRequest.class);
        if (request == null) {
            return;
        }
        Page.Request page = Requests.page(request.pagination);
        Window window = new Window(AuthContext.projectId(c), request.fromDate, request.toDate);
        c.json(200, Requests.answer(Loading.of("loading endpoints", "error loading endpoints",
                () -> EndpointReads.get().list(window, page, request.orderBy)), page));
    }

    static void grouped(Ctx c) {
        EndpointSearchRequest request = Requests.bind(c, EndpointSearchRequest.class);
        String method = request == null ? null : method(c, request.methodFilter);
        if (method == null) {
            return;
        }
        Page.Request page = Requests.page(request.pagination);
        Window window = new Window(AuthContext.projectId(c), request.fromDate, request.toDate);
        c.json(200, Requests.answer(Loading.of("loading grouped endpoints", "error loading stats",
                () -> EndpointReads.get().grouped(window, new NameFilter(request.search, request.rootFilter, method), page,
                        new SortOrder(request.orderBy, request.sortDirection))), page));
    }

    static void ofEndpoint(Ctx c) {
        String endpoint = Requests.requiredName(c, "endpoint");
        EndpointInstancesRequest request = endpoint == null ? null : Requests.bind(c, EndpointInstancesRequest.class);
        if (request == null) {
            return;
        }
        Window window = new Window(AuthContext.projectId(c), request.fromDate, request.toDate);
        Page.Request page = Requests.page(request.pagination);
        Page<Endpoint> found = Loading.of("loading endpoint instances", "error loading endpoints",
                () -> EndpointReads.get().ofEndpoint(window, endpoint, request.search, Requests.withKeys(request.attributeFilters),
                        page, new SortOrder(request.orderBy, request.sortDirection)));
        EndpointReads.DetailStats stats;
        try {
            stats = Loading.of("loading endpoint stats", "error loading endpoint stats",
                    () -> EndpointReads.get().stats(window, endpoint));
        } catch (TelemetryReadException e) {
            c.error(e);
            stats = null;
        }
        c.json(200, new Instances(found.rows(), stats, Requests.pagination(page, found.total())));
    }

    static void chart(Ctx c) {
        EndpointStackedChartRequest request = Requests.bind(c, EndpointStackedChartRequest.class);
        String method = request == null ? null : method(c, request.methodFilter);
        if (method == null) {
            return;
        }
        Window window = new Window(AuthContext.projectId(c), request.fromDate, request.toDate);
        c.json(200, Loading.of("loading stacked chart", "error loading stacked chart data", () -> EndpointReads.get().stackedChart(
                window, request.intervalMinutes < 1 ? DEFAULT_CHART_INTERVAL : request.intervalMinutes,
                CHART_METRICS.contains(request.metricType) ? request.metricType : "total_time",
                new NameFilter(request.search, request.rootFilter, method))));
    }

    static void slowThreshold(Ctx c) {
        String endpoint = Requests.requiredName(c, "endpoint");
        if (endpoint != null) {
            c.json(200, EndpointReads.get().slowThreshold(AuthContext.projectId(c), endpoint)
                    .orElse(new EndpointReads.SlowThreshold(0, "")));
        }
    }

    static void setSlowThreshold(Ctx c) {
        SetSlowEndpointRequest request = Requests.bind(c, SetSlowEndpointRequest.class);
        if (request != null) {
            EndpointReads.get().setSlowThreshold(AuthContext.projectId(c), request.endpoint, request.offsetMs, request.reason);
            c.json(200, GoJson.h("offsetMs", request.offsetMs));
        }
    }

    static void detail(Ctx c) {
        UUID projectId = AuthContext.projectId(c);
        UUID id = Uuids.parse(c.param("endpointId"));
        if (id == null) {
            c.json(400, GoJson.error("Invalid endpointId"));
            return;
        }
        Optional<Endpoint> found = Loading.of("loading endpoint", "error loading endpoint",
                () -> Requests.findNear(c, at -> EndpointReads.get().find(projectId, id, at)));
        if (found.isEmpty()) {
            c.json(404, GoJson.error("Endpoint not found"));
            return;
        }
        Endpoint endpoint = found.get();
        SpanLookup lookup = SpanLookup.under(projectId, endpoint.traceId(), endpoint.spanId(), endpoint.recordedAt());
        SpanGraph graph = Loading.of("loading spans", "error loading spans", () -> SpanGraphs.under(lookup));
        OccurrenceErrors errors = Loading.of("loading exceptions", "error loading all exceptions",
                () -> OccurrenceErrors.under(lookup, graph.spans()));
        c.json(200, new Detail(endpoint, graph.status(), graph.spans(), !graph.spans().isEmpty(), errors.exception(),
                errors.messages()));
    }
}
