package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.query.logql.LogCount;
import com.tracewayapp.traceway.query.logql.LogLine;
import com.tracewayapp.traceway.query.logql.LogSelect;
import com.tracewayapp.traceway.query.promql.engine.Interruption;
import java.util.List;
import java.util.function.Predicate;

/** The logs a LogQL query reads. A failed read throws {@link com.tracewayapp.traceway.repositories.telemetry.sql.StoreException}. */
public interface LogStore {
    /** Hands over the lines one at a time until {@code reader} returns false. */
    void stream(LogSelect select, Interruption interruption, Predicate<LogLine> reader);

    /** Throws {@link LogCount.TooWideException}. */
    List<LogCount.Row> count(LogCount count, Interruption interruption);
}
