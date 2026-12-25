package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.query.promql.engine.Interruption;
import com.tracewayapp.traceway.query.traceql.SpanSelect;
import com.tracewayapp.traceway.query.traceql.StoredSpan;
import java.util.function.Consumer;

/** The spans a TraceQL query reads. A failed read throws {@link com.tracewayapp.traceway.repositories.telemetry.sql.StoreException}. */
public interface SpanStore {
    /** Hands over the stored spans one at a time, those of a trace together. */
    void stream(SpanSelect select, Interruption interruption, Consumer<StoredSpan> consumer);
}
