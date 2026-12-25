package com.tracewayapp.traceway.repositories.telemetry.sql;

/** A failed read of the telemetry store, as opposed to a query that cannot be evaluated. */
public final class StoreException extends RuntimeException {
    public StoreException(Throwable cause) {
        super(cause.getMessage(), cause);
    }
}
