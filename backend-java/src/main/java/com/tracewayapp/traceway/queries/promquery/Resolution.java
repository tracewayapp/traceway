package com.tracewayapp.traceway.queries.promquery;

import java.time.Duration;

/** What a read of point metrics asks for: the points as stored, or one sample per series and bucket. Finest first. */
public enum Resolution {
    RAW(0), MINUTE(60), HOUR(3600), DAY(86400);

    private final int seconds;

    Resolution(int seconds) {
        this.seconds = seconds;
    }

    public int seconds() {
        return seconds;
    }

    public long millis() {
        return seconds * 1000L;
    }

    public Duration duration() {
        return Duration.ofSeconds(seconds);
    }
}
