package com.tracewayapp.traceway.repositories.telemetry;

/** The query a read belongs to was canceled, because its client left. */
public final class ReadCanceledException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    ReadCanceledException(Throwable cause) {
        super("context canceled", cause);
    }
}
