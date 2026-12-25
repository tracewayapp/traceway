package com.tracewayapp.traceway.services.rollup;

import java.time.Duration;

/** Runs from the moment it is made. */
final class Stopwatch {
    private final long started = System.nanoTime();

    Duration elapsed() {
        return Duration.ofNanos(System.nanoTime() - started);
    }

    long millis() {
        return elapsed().toMillis();
    }

    boolean passed(Duration time) {
        return elapsed().compareTo(time) >= 0;
    }
}
