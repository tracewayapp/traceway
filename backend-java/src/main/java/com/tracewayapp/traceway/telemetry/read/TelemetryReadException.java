package com.tracewayapp.traceway.telemetry.read;

import java.sql.SQLException;

/** The telemetry store could not answer a read. */
public final class TelemetryReadException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    TelemetryReadException(SQLException cause) {
        super(cause.getMessage(), cause);
    }

    private TelemetryReadException(String message, TelemetryReadException failure) {
        super(message, failure.getCause());
        setStackTrace(failure.getStackTrace());
    }

    /** The same failure, saying what was being done. */
    public TelemetryReadException during(String what) {
        return new TelemetryReadException(what + ": " + getMessage(), this);
    }
}
