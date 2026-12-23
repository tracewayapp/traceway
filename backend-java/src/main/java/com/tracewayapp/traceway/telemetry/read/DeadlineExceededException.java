package com.tracewayapp.traceway.telemetry.read;

/** A read ran past its {@link ReadDeadline} ({@code context.DeadlineExceeded}). */
public final class DeadlineExceededException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public DeadlineExceededException(Throwable cause) {
        super("context deadline exceeded", cause);
    }
}
