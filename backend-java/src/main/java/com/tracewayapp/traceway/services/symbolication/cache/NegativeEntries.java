package com.tracewayapp.traceway.services.symbolication.cache;

import java.time.Duration;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.function.LongSupplier;

/** Keys that could not be loaded and are left alone for a time, longer after every further failure. */
final class NegativeEntries {
    private static final long NOT_FOUND_NANOS = Duration.ofMinutes(1).toNanos();
    private static final long FAILED_NANOS = Duration.ofSeconds(15).toNanos();
    private static final long MAX_NANOS = Duration.ofMinutes(15).toNanos();
    private static final int MAX_KEYS = 10_000;

    private record Entry(long expiresAt, int failures) {}

    private final LongSupplier clock;
    private final Map<String, Entry> entries = new HashMap<>();
    private long hits;

    /** @param clock nanoseconds, as {@link System#nanoTime} */
    NegativeEntries(LongSupplier clock) {
        this.clock = clock;
    }

    synchronized boolean contains(String key) {
        Entry entry = entries.get(key);
        if (entry == null || isExpired(entry)) {
            return false;
        }
        hits++;
        return true;
    }

    private boolean isExpired(Entry entry) {
        return clock.getAsLong() - entry.expiresAt > 0;
    }

    synchronized void add(String key, boolean notFound) {
        Entry before = entries.get(key);
        if (before == null && entries.size() >= MAX_KEYS) {
            prune();
        }
        int failures = before == null ? 0 : before.failures;
        long nanos = Math.min((notFound ? NOT_FOUND_NANOS : FAILED_NANOS) << Math.min(failures, 16), MAX_NANOS);
        entries.put(key, new Entry(clock.getAsLong() + nanos, failures + 1));
    }

    private void prune() {
        entries.values().removeIf(this::isExpired);
        Iterator<Entry> any = entries.values().iterator();
        while (entries.size() >= MAX_KEYS && any.hasNext()) {
            any.next();
            any.remove();
        }
    }

    synchronized void remove(String key) {
        entries.remove(key);
    }

    synchronized int size() {
        return entries.size();
    }

    synchronized long hits() {
        return hits;
    }
}
