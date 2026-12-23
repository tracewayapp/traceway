package com.tracewayapp.traceway.queries.tracequery;

import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.queries.promql.engine.Interruption;
import java.util.function.Consumer;

/** The spans a TraceQL query reads. A failed read throws {@link com.tracewayapp.traceway.queries.sql.StoreException}. */
public interface SpanStore {
    static SpanStore get() {
        return Repositories.get(SpanStore.class);
    }

    /** Hands over the stored spans one at a time, those of a trace together. */
    void stream(SpanSelect select, Interruption interruption, Consumer<StoredSpan> consumer);
}
