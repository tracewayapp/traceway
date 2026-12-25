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

    private final int max;
    private final long windowNanos;
    private final Map<String, Count> clients = new HashMap<>();

    public FixedWindow(int max, Duration window) {
        this.max = max;
        this.windowNanos = window.toNanos();
    }

    /** Counts a call. Zero when it is within the limit, else how long the client has to wait. */
    public synchronized Duration take(String client) {
        long now = System.nanoTime();
        clients.values().removeIf(count -> now - count.startNanos > windowNanos);
        Count count = clients.computeIfAbsent(client, _ -> new Count(now));
        count.calls++;
        return count.calls <= max ? Duration.ZERO : Duration.ofNanos(Math.max(1, count.startNanos + windowNanos - now));
    }
}
