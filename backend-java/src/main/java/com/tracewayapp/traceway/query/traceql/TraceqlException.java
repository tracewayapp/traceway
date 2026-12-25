package com.tracewayapp.traceway.query.traceql;

/** A query that is not TraceQL. */
final class TraceqlException extends RuntimeException {
    TraceqlException(String message) {
        super(message, null, false, false);
    }
}
