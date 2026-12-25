package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.db.StoredRow;
import java.sql.SQLException;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

/** What the stores spell differently in the statistics over the spans of several projects, and how each runs them. */
public interface SpanStats {
    @FunctionalInterface
    interface Mapper<T> {
        T map(StoredRow row) throws SQLException;
    }

    <T> List<T> list(Sql sql, Mapper<T> mapper);

    /** The condition that a span belongs to one of the projects and one of the traces. */
    Sql inTraces(Collection<UUID> projects, Collection<String> traceIds);

    /** The start of a span in Unix nanoseconds, as a number. */
    String start();

    /** The end of a span in Unix nanoseconds, as a number. */
    String end();

    /** The value of an attribute, with the key as its placeholder; NULL or empty when the span lacks it. */
    String attribute();

    /** Tests a text for a part of it, in any case, with the part as the placeholder. */
    String textContains(String text);

    /** How many spans a service map reads; of more it reads a sample. */
    default int serviceMapBudget() {
        return 2_000_000;
    }
}
