package com.tracewayapp.traceway.telemetry.read;

/** The query a read belongs to was canceled, because its client left ({@code context.Canceled}). */
public final class ReadCanceledException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    ReadCanceledException(Throwable cause) {
        super("context canceled", cause);
    }
}
