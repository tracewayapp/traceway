package com.tracewayapp.traceway.alerting;

import java.time.Duration;

final class Minutes {
    private Minutes() {}

    /** Go's {@code time.Duration(n) * time.Minute}, which wraps around in 64-bit nanoseconds. */
    static Duration of(long n) {
        return Duration.ofNanos(n * 60_000_000_000L);
    }
}
