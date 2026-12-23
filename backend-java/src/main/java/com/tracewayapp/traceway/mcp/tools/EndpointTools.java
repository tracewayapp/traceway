package com.tracewayapp.traceway.mcp.tools;

import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.json.Nullable;
import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.mcp.api.ApiException;
import com.tracewayapp.traceway.mcp.json.Description;
import com.tracewayapp.traceway.mcp.json.Embedded;
import com.tracewayapp.traceway.mcp.json.GoInt;
import com.tracewayapp.traceway.mcp.json.GoStruct;
import com.tracewayapp.traceway.mcp.json.Required;
import com.tracewayapp.traceway.mcp.json.ToolInput;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

/** Endpoints and their requests. */
final class EndpointTools {
    static final List<Tool> READ = List.of(
            Tool.of("list_endpoints", Effect.READ, """
                    Per-endpoint latency stats in a window: request count, p50/p95/p99/avg durations \
                    (nanoseconds), impact score with reason. These endpoint percentiles are computed from raw \
                    request durations. Use query_metrics for percentiles of distribution metrics such as \
                    browser.web_vital.lcp. Read the shape first: high p50 means every request pays the cost \
                    (systemic), p99 much greater than p50 means a tail (contention, pool exhaustion, GC, \
                    retries). Raw percentiles are not adjusted for operator-accepted slowness; check \
                    get_slow_endpoint_config before calling an endpoint slow.""",
                    ListEndpoints.class, ListEndpointsResponse.class, EndpointTools::list),
            Tool.of("list_endpoint_requests", Effect.READ, """
                    One endpoint's individual requests in a window, slowest first by default: each with its id, \
                    recordedAt, duration (nanoseconds), status code and traceId, plus the endpoint's stats \
                    (milliseconds). This is where a request id comes from: pass id and recordedAt to \
                    get_endpoint_request, or traceId and recordedAt to get_trace.""",
                    ListRequests.class, ListEndpointRequestsResponse.class, EndpointTools::requests),
            Tool.of("get_endpoint_request", Effect.READ, """
                    Get one request (transaction) by id (from list_endpoint_requests or a distributed trace \
                    node): the request, its span waterfall, and any linked exception/messages. In the waterfall, \
                    a gap before work starts is itself the finding: time spent queueing, waiting on a lock, or \
                    acquiring a pool connection.""",
                    GetRequest.class, EndpointDetailResponse.class, EndpointTools::request),
            Tool.of("endpoints_chart", Effect.READ, """
                    Endpoint latency bucketed over time: the top 5 endpoints ranked by metric_type (plus an \
                    Other bucket), each as a {timestamp, endpoint, value} series in milliseconds. Use it to \
                    pinpoint WHEN latency changed: read down one endpoint's buckets for the first one that \
                    jumped. Each timestamp is the start of its bucket, so the change happened inside that \
                    bucket; re-run it with from/to and an interval_minutes of 15 or less before reporting the \
                    time. A non-top-5 endpoint folds into Other; bisect list_endpoints over narrowing from/to \
                    windows for it instead.""",
                    Chart.class, EndpointChartResponse.class, EndpointTools::chart),
            Tool.of("get_slow_endpoint_config", Effect.READ, """
                    Whether an operator marked an endpoint as expected-slow: offsetMs is the accepted latency \
                    allowance and reason the operator's note; offsetMs 0 means not marked. The offset shifts \
                    apdex/impact thresholds server-side but raw p50/p95/p99 are never offset-adjusted, so \
                    compare p95 against offsetMs, not against zero. Check this before reporting an endpoint as \
                    slow.""",
                    GetSlow.class, SlowEndpointResponse.class, EndpointTools::slow));

    static final List<Tool> WRITE = List.of(
            Tool.passThrough("set_slow_endpoint", Effect.IDEMPOTENT, """
                    Mark an endpoint as expected-slow: offset_ms is the accepted latency allowance and reason \
                    the note shown to the team. offset_ms 0 removes the mark. It shifts apdex and impact scoring \
                    for that endpoint, so only set it when the user decided the latency is acceptable. MUTATING.""",
                    SetSlow.class, EndpointTools::setSlow));

    private static final List<String> ORDER_BY = List.of("impact", "count", "p95", "lastSeen");
    private static final List<String> REQUESTS_ORDER_BY = List.of("duration", "recordedAt", "statusCode");
    private static final List<String> CHART_METRICS = List.of("total_time", "p50", "p95", "p99");
    private static final String ENDPOINT_REQUIRED =
            "endpoint is required: the endpoint name exactly as returned by list_endpoints";

    private EndpointTools() {}

    @ToolInput
    @GoStruct("mcpserver.listEndpointsIn")
    record ListEndpoints(
            @Embedded ProjectIn project,
            @Embedded TimeRangeIn range,
            @Embedded PageIn paging,
            @Description("""
                    Free-text filter for endpoint names, e.g. GET /api/users/:id. URL-decode names taken from \
                    dashboard URLs first.""")
            String search,
            @Description("Sort field: impact (default), count, p95, or lastSeen.") String orderBy,
            @Description("asc or desc (default).") String sortDirection) {}

    record ListEndpointsResponse(
            List<EndpointStats> data,
            Pagination pagination) {}

    record EndpointStats(
            String endpoint,
            @GoInt(GoInt.Width.UINT64) long count,
            long p50Duration,
            long p95Duration,
            long p99Duration,
            long avgDuration,
            OffsetDateTime lastSeen,
            double impact,
            String impactReason) {}

    private static ListEndpointsResponse list(ToolCall call, ListEndpoints in) throws ToolException, ApiException {
        String path = in.project.path("/api/endpoints/grouped");
        Fields body = Fields.of(in.range.resolve(), in.paging.resolve())
                .setUnlessEmpty("search", in.search)
                .orderBy(ToolCall.oneOf("order_by", in.orderBy, "impact", ORDER_BY))
                .set("sortDirection", ToolCall.oneOf("sort_direction", in.sortDirection, "desc", LogTools.SORT_DIRECTIONS));
        return call.api().post(path, body, ListEndpointsResponse.class);
    }

    @ToolInput
    @GoStruct("mcpserver.listEndpointRequestsIn")
    record ListRequests(
            @Embedded ProjectIn project,
            @Embedded TimeRangeIn range,
            @Embedded PageIn paging,
            @Description("The endpoint name exactly as list_endpoints returns it, like GET /api/users/:id.")
            @Required String endpoint,
            @Description("Match request attribute values, such as a user id.") String search,
            @Description("Sort field: duration (default), recordedAt, or statusCode.") String orderBy,
            @Description("asc or desc (default).") String sortDirection) {}

    record ListEndpointRequestsResponse(
            List<Endpoint> data,
            @Nullable EndpointRequestStats stats,
            Pagination pagination) {}

    record EndpointRequestStats(
            long count,
            double avgDuration,
            double medianDuration,
            double p95Duration,
            double p99Duration,
            double apdex,
            double errorRate,
            double throughput,
            boolean isStream) {}

    private static ListEndpointRequestsResponse requests(ToolCall call, ListRequests in) throws ToolException, ApiException {
        String path = in.project.path("/api/endpoints/endpoint");
        if (in.endpoint.isEmpty()) {
            throw ToolException.usage(ENDPOINT_REQUIRED);
        }
        Fields body = Fields.of(in.range.resolve(), in.paging.resolve())
                .setUnlessEmpty("search", in.search)
                .orderBy(ToolCall.oneOf("order_by", in.orderBy, "duration", REQUESTS_ORDER_BY))
                .set("sortDirection", ToolCall.oneOf("sort_direction", in.sortDirection, "desc", LogTools.SORT_DIRECTIONS));
        return call.api().post(path + "&endpoint=" + ToolCall.escape(in.endpoint), body, ListEndpointRequestsResponse.class);
    }

    @ToolInput
    @GoStruct("mcpserver.getEndpointRequestIn")
    record GetRequest(
            @Embedded ProjectIn project,
            @Description("""
                    The request's UUID, from list_endpoint_requests, a dashboard \
                    /endpoints/<endpoint>/<endpointId> URL or a distributed trace node.""")
            @Required String id,
            @Description("""
                    REQUIRED for a fast lookup: the record's timestamp, RFC3339. Approximate is fine (within \
                    24h). Recover it from the dashboard URL's ?t= param or the trace node; see \
                    traceway://knowledge/timestamps. Never pass the current time for an old record.""")
            @Required String recordedAt) {}

    record EndpointDetailResponse(
            @Nullable Endpoint endpoint,
            @OmitEmpty @Nullable SpanGraphStatus spanGraphStatus,
            List<Span> spans,
            boolean hasSpans,
            @OmitEmpty @Nullable LinkedException exception,
            List<LinkedMessage> messages) {}

    private static EndpointDetailResponse request(ToolCall call, GetRequest in) throws ToolException, ApiException {
        return RecordLookup.read(call, in.project, "/api/endpoints/", in.id, in.recordedAt, EndpointDetailResponse.class);
    }

    @ToolInput
    @GoStruct("mcpserver.endpointsChartIn")
    record Chart(
            @Embedded ProjectIn project,
            @Embedded TimeRangeIn range,
            @Description("Metric to chart: total_time, p50, p95 (default), or p99.") String metricType,
            @Description("""
                    Bucket size in minutes. Default is the server's (5). Use a coarse interval over a wide \
                    window first, then re-run the suspect span with a finer one.""")
            long intervalMinutes) {}

    record EndpointChartResponse(
            List<String> endpoints,
            List<EndpointChartPoint> series) {}

    record EndpointChartPoint(
            OffsetDateTime timestamp,
            String endpoint,
            double value) {}

    private static EndpointChartResponse chart(ToolCall call, Chart in) throws ToolException, ApiException {
        String path = in.project.path("/api/endpoints/chart");
        Fields body = Fields.of(in.range.resolve())
                .set("metricType", ToolCall.oneOf("metric_type", in.metricType, "p95", CHART_METRICS))
                .setUnlessEmpty("intervalMinutes", in.intervalMinutes);
        if (in.intervalMinutes < 0) {
            throw ToolException.usage("interval_minutes must be 0 (server default) or positive");
        }
        return call.api().post(path, body, EndpointChartResponse.class);
    }

    @ToolInput
    @GoStruct("mcpserver.getSlowEndpointConfigIn")
    record GetSlow(
            @Embedded ProjectIn project,
            @Description("""
                    The endpoint name exactly as listed, e.g. GET /api/reports/export. URL-decode names taken \
                    from dashboard URLs first.""")
            @Required String endpoint) {}

    record SlowEndpointResponse(
            @GoInt(GoInt.Width.UINT32) long offsetMs,
            String reason) {}

    private static SlowEndpointResponse slow(ToolCall call, GetSlow in) throws ToolException, ApiException {
        String path = in.project.path("/api/endpoints/slow");
        if (in.endpoint.isEmpty()) {
            throw ToolException.usage(ENDPOINT_REQUIRED);
        }
        return call.api().get(path + "&endpoint=" + ToolCall.escape(in.endpoint), SlowEndpointResponse.class);
    }

    @ToolInput
    @GoStruct("mcpserver.setSlowEndpointIn")
    record SetSlow(
            @Embedded ProjectIn project,
            @Description("The endpoint name exactly as list_endpoints shows it, like GET /api/users/:id.")
            @Required String endpoint,
            @Description("Accepted extra latency in milliseconds. 0 removes the mark.")
            @Required @GoInt(GoInt.Width.UINT32) long offsetMs,
            @Description("Why this latency is acceptable, shown to the team.") String reason) {}

    private static Map<String, Object> setSlow(ToolCall call, SetSlow in) throws ToolException, ApiException {
        String path = in.project.path("/api/endpoints/slow");
        if (in.endpoint.isEmpty()) {
            throw ToolException.usage("endpoint is required");
        }
        call.api().send("POST", path, GoJson.h("endpoint", in.endpoint, "offsetMs", in.offsetMs, "reason", in.reason));
        return GoJson.h("status", "updated", "endpoint", in.endpoint, "offsetMs", in.offsetMs);
    }
}
