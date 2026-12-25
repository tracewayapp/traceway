package com.tracewayapp.traceway.repositories.telemetry.embedded;

import com.google.protobuf.ByteString;
import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.controllers.TelemetryDatabase;
import com.tracewayapp.traceway.repositories.telemetry.SpanContext;
import com.tracewayapp.traceway.repositories.telemetry.SpanLookup;
import com.tracewayapp.traceway.repositories.telemetry.SpanRepository;
import com.tracewayapp.traceway.repositories.telemetry.SpanTimes;
import com.tracewayapp.traceway.repositories.telemetry.SpanWrite;
import com.tracewayapp.traceway.repositories.telemetry.Sql;
import io.opentelemetry.proto.common.v1.InstrumentationScope;
import io.opentelemetry.proto.resource.v1.Resource;
import io.opentelemetry.proto.trace.v1.Span;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code otel_span_plan_duckdb_test.go}: a trace among many is found by the index, not by reading every span. */
class DuckDbDialectTest {
    private static final Instant START = Instant.parse("2026-06-01T12:00:00Z");
    private static final int SPANS = 10_000;

    private static SpanWrite span(UUID project, int trace) {
        String traceId = "%032x".formatted(trace + 1);
        String spanId = "%016x".formatted(trace + 1);
        Span span = Span.newBuilder().setTraceId(ByteString.copyFrom(HexFormat.of().parseHex(traceId)))
                .setSpanId(ByteString.copyFrom(HexFormat.of().parseHex(spanId))).setName("GET /orders")
                .setStartTimeUnixNano(SpanTimes.toNanos(START)).setEndTimeUnixNano(SpanTimes.toNanos(START.plusSeconds(1))).build();
        return new SpanWrite(project, traceId, spanId, "", span.getName(), START, 1_000_000_000, 2, 0, "api", "", Map.of(), span,
                SpanContext.ofNative(Resource.getDefaultInstance(), InstrumentationScope.getDefaultInstance()));
    }

    private static String plan(EmbeddedSql sql, Sql condition) {
        return String.join("\n", sql.list(Sql.of("EXPLAIN ANALYZE SELECT span_id FROM spans_v2 WHERE ").add(condition),
                row -> row.text("explain_value")));
    }

    @Test
    void findsATraceByItsIndex(@TempDir Path directory) {
        try (TelemetryDatabase database = new TelemetryDatabase(directory, Storage.DUCKDB)) {
            UUID project = UUID.randomUUID();
            database.parts.get(SpanRepository.class).insertNative(IntStream.range(0, SPANS).mapToObj(i -> span(project, i)).toList());
            EmbeddedDialect dialect = database.parts.get(EmbeddedDialect.class);
            String traceId = "%032x".formatted(17);
            for (Sql condition : List.of(dialect.inTrace(project, traceId),
                    dialect.inTraces(List.of(SpanLookup.trace(project, traceId, START))))) {
                String plan = plan(database.parts.get(EmbeddedSql.class), condition);
                assertTrue(plan.contains("Index Scan"), plan);
            }
        }
    }
}
