package com.tracewayapp.traceway.queries.promql.engine;

/** A query that failed while it ran. */
public final class QueryException extends RuntimeException {
    public enum Kind { TOO_MANY_SAMPLES, TIMEOUT, CANCELED, SOURCE, EXECUTION }

    private final Kind kind;

    QueryException(Kind kind, String message) {
        super(message, null, false, false);
        this.kind = kind;
    }

    private QueryException(String message, Throwable cause) {
        super(message, cause, false, false);
        this.kind = Kind.SOURCE;
    }

    /** A failure of the {@link SeriesSource}, which is the cause. */
    static QueryException source(String message, RuntimeException cause) {
        return new QueryException(message, cause);
    }

    static QueryException execution(String message) {
        return new QueryException(Kind.EXECUTION, message);
    }

    public Kind kind() {
        return kind;
    }
}
