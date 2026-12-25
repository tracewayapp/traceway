package com.tracewayapp.traceway.repositories.telemetry.embedded;

import com.tracewayapp.traceway.config.EmbeddedStorage;
import com.tracewayapp.traceway.db.Database;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.Dialect;
import com.tracewayapp.traceway.query.promql.engine.Interruption;
import com.tracewayapp.traceway.query.traceql.SpanSelect;
import com.tracewayapp.traceway.query.traceql.StoredSpan;
import com.tracewayapp.traceway.repositories.telemetry.Row;
import com.tracewayapp.traceway.repositories.telemetry.SpanStore;
import com.tracewayapp.traceway.repositories.telemetry.sql.SqlRead;
import java.util.UUID;
import java.util.function.Consumer;
import org.springframework.stereotype.Repository;

/** Spans of an embedded telemetry store. {@link SqlRead} gives times the form the store keeps them in. */
@Repository
@EmbeddedStorage
class EmbeddedSpanStore implements SpanStore {
    private static final String COLUMNS = "trace_id, span_id, parent_span_id, duration, otlp";
    private static final SpanSelect.Dialect SQLITE = new SpanSelect.Dialect("json_extract(span_attributes, '$.\"' || ? || '\"')",
        "substr(%s, 1, 1) = '['", "CAST(start_time_unix_nano AS INTEGER)", "otlp", COLUMNS, UUID::toString, time -> time);
    private static final SpanSelect.Dialect DUCKDB = new SpanSelect.Dialect("json_extract_string(span_attributes, '$.\"' || ? || '\"')",
        "starts_with(%s, '[')", "start_time_unix_nano", "otlp", COLUMNS, UUID::toString, time -> time);

    private final Database database;

    EmbeddedSpanStore(Db db) {
        this.database = db.telemetry();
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
