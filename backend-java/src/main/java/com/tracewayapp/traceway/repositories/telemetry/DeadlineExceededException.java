package com.tracewayapp.traceway.repositories.telemetry;

/** A read ran past its {@link ReadDeadline}. */
public final class DeadlineExceededException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public DeadlineExceededException(Throwable cause) {
        super("context deadline exceeded", cause);
    }
}
