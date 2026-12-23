package com.tracewayapp.traceway.queries.logquery;

import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.queries.promql.engine.Interruption;
import java.util.List;
import java.util.function.Predicate;

/** The logs a LogQL query reads. A failed read throws {@link com.tracewayapp.traceway.queries.sql.StoreException}. */
public interface LogStore {
    static LogStore get() {
        return Repositories.get(LogStore.class);
    }

    /** Hands over the lines one at a time until {@code reader} returns false. */
    void stream(LogSelect select, Interruption interruption, Predicate<LogLine> reader);

    /** Throws {@link LogCount.TooWideException}. */
    List<LogCount.Row> count(LogCount count, Interruption interruption);
}
