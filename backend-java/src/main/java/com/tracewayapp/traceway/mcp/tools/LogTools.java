package com.tracewayapp.traceway.mcp.tools;

import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.mcp.api.ApiException;
import com.tracewayapp.traceway.mcp.json.Description;
import com.tracewayapp.traceway.mcp.json.Embedded;
import com.tracewayapp.traceway.mcp.json.GoInt;
import com.tracewayapp.traceway.mcp.json.GoStruct;
import com.tracewayapp.traceway.mcp.json.ToolInput;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Log records. */
final class LogTools {
    static final List<Tool> READ = List.of(
            Tool.of("query_logs", Effect.READ, """
                    Search log records by window, service, severity, text, or trace. min_severity is an OTel \
                    severity number, never a name: 1 TRACE, 5 DEBUG, 9 INFO, 13 WARN, 17 ERROR, 21 FATAL; use 17 \
                    for errors and worse. trace_id returns one request's logs and is often the fastest route to \
                    a root cause.""",
                    QueryLogs.class, QueryLogsResponse.class, LogTools::query));

    private static final List<String> SEARCH_TYPES = List.of("body", "attribute");
    static final List<String> SORT_DIRECTIONS = List.of("asc", "desc");

    private LogTools() {}

    @ToolInput
    @GoStruct("mcpserver.queryLogsIn")
    record QueryLogs(
            @Embedded ProjectIn project,
            @Embedded TimeRangeIn range,
            @Embedded PageIn paging,
            @Description("Free-text search.") String search,
            @Description("What search matches: body (default) searches log bodies, attribute searches attribute values.")
            String searchType,
            @Description("""
                    Minimum OTel severity NUMBER, never a name: 1 TRACE, 5 DEBUG, 9 INFO, 13 WARN, 17 ERROR, 21 \
                    FATAL. Use 17 for errors and worse.""")
            @GoInt(GoInt.Width.UINT8) long minSeverity,
            @Description("Filter to one service.") String serviceName,
            @Description("Filter to one OpenTelemetry trace: returns the logs of a single request.") String traceId,
            @Description("asc or desc (default) by timestamp.") String sortDirection) {}

    record QueryLogsResponse(
            List<LogRecord> data,
            Pagination pagination) {}

    record LogRecord(
            UUID id,
            OffsetDateTime timestamp,
            String severityText,
            @GoInt(GoInt.Width.UINT8) long severityNumber,
            String serviceName,
            String body,
            @OmitEmpty String traceId,
            @OmitEmpty String spanId,
            @OmitEmpty Map<String, String> resourceAttributes,
            @OmitEmpty String scopeName,
            @OmitEmpty Map<String, String> logAttributes) {}

    private static QueryLogsResponse query(ToolCall call, QueryLogs in) throws ToolException, ApiException {
        String path = in.project.path("/api/logs");
        Fields body = Fields.of(in.range.resolve(), in.paging.resolve())
                .setUnlessEmpty("search", in.search)
                .set("searchType", ToolCall.oneOf("search_type", in.searchType, "body", SEARCH_TYPES))
                .setUnlessEmpty("minSeverity", in.minSeverity)
                .setUnlessEmpty("serviceName", in.serviceName)
                .setUnlessEmpty("traceId", in.traceId)
                .orderBy("timestamp")
                .set("sortDirection", ToolCall.oneOf("sort_direction", in.sortDirection, "desc", SORT_DIRECTIONS));
        return call.api().post(path, body, QueryLogsResponse.class);
    }
}
