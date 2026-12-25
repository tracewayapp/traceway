package com.tracewayapp.traceway.repositories.telemetry;

/** The telemetry store could not answer a read. */
public final class TelemetryReadException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public TelemetryReadException(Exception cause) {
        super(cause.getMessage(), cause);
    }
}
