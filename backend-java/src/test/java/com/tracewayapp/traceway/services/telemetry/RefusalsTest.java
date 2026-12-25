package com.tracewayapp.traceway.services.telemetry;

import com.tracewayapp.traceway.dto.telemetry.LogChartRequest;
import com.tracewayapp.traceway.dto.telemetry.LogListRequest;
import com.tracewayapp.traceway.dto.telemetry.SpanChartRequest;
import com.tracewayapp.traceway.dto.telemetry.SpanSearchRequest;
import com.tracewayapp.traceway.dto.telemetry.VisitorPathsRequest;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.json.Json;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the reads refuse before they ask a store, which is why these services get none. */
class RefusalsTest {
    private static final UUID PROJECT = UUID.randomUUID();
    private static final String DAY = "\"fromDate\": \"2026-01-01T00:00:00Z\", \"toDate\": \"2026-01-02T00:00:00Z\"";
    private static final Instant FROM = Instant.parse("2026-01-01T00:00:00Z");

    private static void refused(int status, String message, Executable read) {
        ApiException refused = assertThrows(ApiException.class, read);
        assertEquals(status, refused.status());
        assertTrue(refused.getMessage().startsWith(message), refused.getMessage());
    }

    private static void spans(String message, String fields) {
        SpanService service = new SpanService(null, null);
        refused(422, message, () -> service.search(PROJECT, Json.decode("{" + fields + "}", SpanSearchRequest.class)));
        refused(422, message, () -> service.series(PROJECT, Json.decode("{" + fields + "}", SpanChartRequest.class)));
    }

    @Test
    void ofSpans() {
        spans("A time range is required.", "\"fromDate\": \"2026-01-01T00:00:00Z\"");
        spans("The time range ends before it starts.",
                "\"fromDate\": \"2026-01-02T00:00:00Z\", \"toDate\": \"2026-01-01T00:00:00Z\"");
        spans("Span search covers at most 31 days.",
                "\"fromDate\": \"2026-01-01T00:00:00Z\", \"toDate\": \"2026-03-01T00:00:00Z\"");
        spans("A trace ID is 32 hexadecimal characters.", DAY + ", \"traceId\": \"abc\"");
        spans("Unknown span kind or status.", DAY + ", \"kind\": 6");
        for (String operator : List.of("\"serviceName\": \"api\", \"serviceOp\": \"?=\"", "\"kindOp\": \"!=\"",
                "\"traceId\": \"" + "ab".repeat(16) + "\", \"traceIdOp\": \"~=\"")) {
            spans("Invalid span field operator.", operator);
        }
        for (String filter : List.of("null", "{\"field\": \"project_id\", \"value\": \"x\"}",
                "{\"field\": \"serviceName\", \"op\": \"!=\"}", "{\"field\": \"kind\", \"op\": \"~=\", \"value\": \"2\"}")) {
            spans("Invalid span field filter.", DAY + ", \"fieldFilters\": [" + filter + "]");
        }
        spans("Unknown span kind or status.",
                DAY + ", \"fieldFilters\": [{\"field\": \"kind\", \"op\": \"!=\", \"value\": \"9\"}]");
        spans("The maximum duration must be at least the minimum duration.",
                DAY + ", \"minDurationMs\": 5, \"maxDurationMs\": 1");
        spans("An attribute filter needs a value.", DAY + ", \"attributeFilters\": [{\"key\": \"a\"}]");
        spans("Attribute keys cannot contain quotes or backslashes.",
                DAY + ", \"attributeFilters\": [{\"key\": \"a\\\"\", \"value\": \"b\"}]");
    }

    @Test
    void ofLogs() {
        LogService service = new LogService(null, null, null);
        refused(400, "distributedTraceId is no longer supported",
                () -> service.list(PROJECT, 1, Json.decode("{\"distributedTraceId\": null}", LogListRequest.class)));
        refused(400, "invalid traceId",
                () -> service.list(PROJECT, 1, Json.decode("{\"traceId\": \"abc\"}", LogListRequest.class)));
        for (String operator : List.of("\"serviceName\": \"api\", \"serviceOp\": \"?=\"", "\"serviceOp\": \"!=\"",
                "\"spanId\": \"abc\", \"spanIdOp\": \"~=\"",
                "\"traceId\": \"" + "ab".repeat(16) + "\", \"traceIdOp\": \"!=\", \"wholeTrace\": true")) {
            refused(400, "invalid log field operator",
                    () -> service.list(PROJECT, 1, Json.decode("{" + operator + "}", LogListRequest.class)));
        }
        for (String filter : List.of("{\"field\": \"project_id\", \"op\": \"=\", \"value\": \"x\"}",
                "{\"field\": \"serviceName\", \"op\": \"!=\"}", "{\"field\": \"spanId\", \"op\": \"~=\", \"value\": \"ab\"}",
                "{\"field\": \"traceId\", \"op\": \"!=\", \"value\": \"nope\"}")) {
            refused(400, "invalid log field filter",
                    () -> service.list(PROJECT, 1, Json.decode("{\"fieldFilters\": [" + filter + "]}", LogListRequest.class)));
        }
        refused(422, "A search takes at most 20 filters", () -> service.list(PROJECT, 1, Json.decode("{\"fieldFilters\": ["
                + String.join(", ", Collections.nCopies(21, "{}")) + "]}", LogListRequest.class)));
        refused(400, "wholeTrace requires a traceId",
                () -> service.list(PROJECT, 1, Json.decode("{\"wholeTrace\": true}", LogListRequest.class)));
        refused(422, "Body search over more than 24 hours requires a filter", () -> service.list(PROJECT, 1, Json.decode(
                "{\"fromDate\": \"2026-01-01T00:00:00Z\", \"toDate\": \"2026-01-05T00:00:00Z\", \"search\": \"a\"}",
                LogListRequest.class)));
        refused(422, "attribute.scope must be resource, scope or log",
                () -> service.series(PROJECT, 1, Json.decode("{" + DAY + "}", LogChartRequest.class)));
        refused(422, "attribute.key is required", () -> service.distribution(PROJECT, 1,
                Json.decode("{" + DAY + ", \"attribute\": {\"scope\": \"log\"}}", LogChartRequest.class)));
    }

    @Test
    void ofVisitorPaths() {
        VisitorPathService service = new VisitorPathService(null);
        Instant to = FROM.plusSeconds(60);
        String times = "from and to must be RFC 3339 times, from before to";
        refused(400, times, () -> service.get(PROJECT, paths(null, to, "", List.of(), "")));
        refused(400, times, () -> service.get(PROJECT, paths(FROM, FROM, "", List.of(), "")));
        refused(422, "Choose a period of 90 days or less.",
                () -> service.get(PROJECT, paths(FROM, Instant.parse("2026-06-01T00:00:00Z"), "", List.of(), "")));
        refused(400, "Choose a depth of 5, 10, 20, or all.", () -> service.get(PROJECT, paths(FROM, to, "7", List.of(), "")));
        for (String filter : List.of("", "null", "{", "{\"key\": \" \"}")) {
            refused(400, "Each filter needs an attribute key.",
                    () -> service.get(PROJECT, paths(FROM, to, "all", List.of(filter), "")));
        }
        refused(400, "Choose at most 16 session filters.",
                () -> service.get(PROJECT, paths(FROM, to, "", Collections.nCopies(17, "{\"key\": \"a\"}"), "")));
        refused(400, "Choose an attribute key.", () -> service.get(PROJECT, paths(FROM, to, "", List.of(), "values")));
        refused(400, "Choose key or value suggestions.", () -> service.get(PROJECT, paths(FROM, to, "", List.of(), "names")));
    }

    private static VisitorPathsRequest paths(Instant from, Instant to, String depth, List<String> filters, String suggest) {
        return new VisitorPathsRequest(from, to, depth, "", filters, suggest, "", "");
    }
}
