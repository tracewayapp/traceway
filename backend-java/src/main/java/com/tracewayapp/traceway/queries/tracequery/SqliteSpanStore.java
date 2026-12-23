package com.tracewayapp.traceway.queries.tracequery;

import com.tracewayapp.traceway.db.Database;
import com.tracewayapp.traceway.db.SqlTimes;
import com.tracewayapp.traceway.queries.promql.engine.Interruption;
import java.util.UUID;
import java.util.function.Consumer;

/** Spans of the SQLite telemetry store. */
public final class SqliteSpanStore implements SpanStore {
    private static final SpanSelect.Dialect DIALECT = new SpanSelect.Dialect("json_extract(span_attributes, '$.\"' || ? || '\"')",
        "substr(%s, 1, 1) = '['", "CAST(start_time_unix_nano AS INTEGER)", "otlp",
        "trace_id, span_id, parent_span_id, duration, otlp", UUID::toString, SqlTimes::fixedNano);

    private final Database database;

    public SqliteSpanStore(Database database) {
        this.database = database;
    }

    @Override
    public void stream(SpanSelect select, Interruption interruption, Consumer<StoredSpan> consumer) {
        select.sql(DIALECT).run(database, interruption, row -> {
            byte[] payload = row.getBytes(5);
            consumer.accept(new StoredSpan(row.getString(1), row.getString(2), row.getString(3), row.getLong(4), payload, payload));
            return true;
        });
    }
}
