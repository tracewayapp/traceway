package com.tracewayapp.traceway.services.ingest;

/** Times the stages of an upload one after the other. */
public final class Stopwatch {
    private long started = System.nanoTime();

    /** Milliseconds since the previous call, or since this was created. */
    public double lapMillis() {
        long now = System.nanoTime();
        double millis = (now - started) / 1e6;
        started = now;
        return millis;
    }
}
