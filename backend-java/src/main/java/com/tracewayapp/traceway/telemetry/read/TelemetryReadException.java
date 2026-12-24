package com.tracewayapp.traceway.telemetry.read;

/** The telemetry store could not answer a read. */
public final class TelemetryReadException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    TelemetryReadException(Exception cause) {
        super(cause.getMessage(), cause);
    }
}
