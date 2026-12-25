package com.tracewayapp.traceway.error;

import java.time.Duration;

/** Refuses a client that calls an endpoint more often than it may, and says when it can come back. */
public final class TooManyRequestsException extends ApiException {
    public TooManyRequestsException(Duration wait) {
        this(Math.max(1, (wait.toNanos() + 999_999_999) / 1_000_000_000));
    }

    private TooManyRequestsException(long seconds) {
        super(429, "Too many requests, try again in " + seconds + "s");
        with("Retry-After", Long.toString(seconds));
    }
}
