package com.tracewayapp.traceway.util;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

/** Counts the calls of each client in windows that begin with its first one. */
public final class FixedWindow {
    private static final class Count {
        private final long startNanos;
        private int calls;

        Count(long startNanos) {
            this.startNanos = startNanos;
        }
    }

    /** How often the windows that are over are dropped: looking at every client on every call is slow once there are many. */
    private static final long SWEEP_NANOS = Duration.ofSeconds(10).toNanos();

    private final int max;
    private final long windowNanos;
    private final Map<String, Count> clients = new HashMap<>();
    private long sweptNanos = System.nanoTime();

    public FixedWindow(int max, Duration window) {
        this.max = max;
        this.windowNanos = window.toNanos();
    }

    /** Counts a call. Zero when it is within the limit, else how long the client has to wait. */
    public synchronized Duration take(String client) {
        long now = System.nanoTime();
        if (now - sweptNanos > SWEEP_NANOS) {
            clients.values().removeIf(count -> isOver(count, now));
            sweptNanos = now;
        }
        Count count = clients.compute(client, (_, known) -> known == null || isOver(known, now) ? new Count(now) : known);
        count.calls++;
        return count.calls <= max ? Duration.ZERO : Duration.ofNanos(Math.max(1, count.startNanos + windowNanos - now));
    }

    private boolean isOver(Count count, long now) {
        return now - count.startNanos > windowNanos;
    }
}
