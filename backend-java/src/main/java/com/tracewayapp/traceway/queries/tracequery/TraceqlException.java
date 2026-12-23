package com.tracewayapp.traceway.queries.tracequery;

/** A query that is not TraceQL. */
final class TraceqlException extends RuntimeException {
    TraceqlException(String message) {
        super(message, null, false, false);
    }
}
