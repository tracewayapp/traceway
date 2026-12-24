package com.tracewayapp.traceway.queries.tracequery;

import com.tracewayapp.traceway.queries.promql.engine.Interruption;
import com.tracewayapp.traceway.queries.sql.ClickHouseRead;
import com.tracewayapp.traceway.queries.sql.SqlRead;
import com.tracewayapp.traceway.telemetry.store.SpanContext;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;

/** Spans in ClickHouse, which keeps attributes in a map and the resource, scope and span of a payload apart. */
@Singleton
public final class ClickHouseSpanStore implements SpanStore {
    /** A read is held by time and memory; a large sort spills to disk. */
    private static final String SETTINGS = " SETTINGS max_execution_time=30, timeout_overflow_mode='throw',"
            + " max_memory_usage=2147483648, max_bytes_before_external_sort=536870912, optimize_read_in_order=1";
    private static final SpanSelect.Dialect DIALECT = new SpanSelect.Dialect("span_attributes[?]", "startsWith(%s, '[')",
            "start_time_unix_nano", "span_version",
            "trace_id, span_id, parent_span_id, duration, span_version, resource_pb, scope_pb, span_pb", id -> id, time -> time);

    private final ClickHouseRead clickHouseRead;

    @Inject
    ClickHouseSpanStore(ClickHouseRead clickHouseRead) {
        this.clickHouseRead = clickHouseRead;
    }

    @Override
    public void stream(SpanSelect select, Interruption interruption, Consumer<StoredSpan> consumer) {
        SqlRead read = new SqlRead().add(select.sql(DIALECT)).add(SETTINGS);
        clickHouseRead.run(read, interruption, row -> {
            consumer.accept(new StoredSpan(row.text("trace_id"), row.text("span_id"), row.text("parent_span_id"),
                    row.number("duration"), SpanContext.payload(row.bytes("resource_pb"), row.bytes("scope_pb"), row.bytes("span_pb")),
                    row.text("span_version").getBytes(StandardCharsets.UTF_8)));
            return true;
        });
    }
}
