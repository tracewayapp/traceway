package com.tracewayapp.traceway.queries.tracequery;

import com.tracewayapp.traceway.db.Database;
import com.tracewayapp.traceway.db.Dialect;
import com.tracewayapp.traceway.queries.promql.engine.Interruption;
import com.tracewayapp.traceway.queries.sql.SqlRead;
import com.tracewayapp.traceway.telemetry.read.Row;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;

/** Spans of an embedded telemetry store. {@link SqlRead} gives times the form the store keeps them in. */
public final class EmbeddedSpanStore implements SpanStore {
    private static final String COLUMNS = "trace_id, span_id, parent_span_id, duration, otlp";
    private static final SpanSelect.Dialect SQLITE = new SpanSelect.Dialect("json_extract(span_attributes, '$.\"' || ? || '\"')",
        "substr(%s, 1, 1) = '['", "CAST(start_time_unix_nano AS INTEGER)", "otlp", COLUMNS, UUID::toString, Function.identity());
    private static final SpanSelect.Dialect DUCKDB = new SpanSelect.Dialect("json_extract_string(span_attributes, '$.\"' || ? || '\"')",
        "starts_with(%s, '[')", "start_time_unix_nano", "otlp", COLUMNS, UUID::toString, Function.identity());

    private final Database database;

    public EmbeddedSpanStore(Database database) {
        this.database = database;
    }

    @Override
    public void stream(SpanSelect select, Interruption interruption, Consumer<StoredSpan> consumer) {
        select.sql(database.dialect() == Dialect.DUCKDB ? DUCKDB : SQLITE).run(database, interruption, columns -> {
            Row row = new Row(columns);
            byte[] payload = row.bytes("otlp");
            consumer.accept(new StoredSpan(row.text("trace_id"), row.text("span_id"), row.text("parent_span_id"), row.number("duration"),
                payload, payload));
            return true;
        });
    }
}
