package com.tracewayapp.traceway.queries;

/** A PromQL, LogQL or TraceQL query that has no answer. The types are those of the Prometheus HTTP API. */
public final class QueryError extends RuntimeException {
    public enum Type {
        BAD_DATA("bad_data"), EXECUTION("execution"), TIMEOUT("timeout"), CANCELED("canceled"), INTERNAL("internal");

        private final String text;

        Type(String text) {
            this.text = text;
        }

        @Override
        public String toString() {
            return text;
        }
    }

    private final Type type;

    public QueryError(Type type, String message) {
        this(type, message, null);
    }

    public QueryError(Type type, String message, Throwable cause) {
        super(message, cause);
        this.type = type;
    }

    public static QueryError badData(String message) {
        return new QueryError(Type.BAD_DATA, message);
    }

    public static QueryError execution(String message) {
        return new QueryError(Type.EXECUTION, message);
    }

    public Type type() {
        return type;
    }
}
