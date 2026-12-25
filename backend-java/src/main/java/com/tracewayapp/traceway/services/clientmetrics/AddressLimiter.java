package com.tracewayapp.traceway.services.clientmetrics;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.IntSupplier;

/** What one address may add to one project per minute, so a single client cannot move a percentile. */
final class AddressLimiter {
    private record Key(UUID projectId, String ip) {}

    private static final class Window {
        private final long minute;
        private double count;

        Window(long minute) {
            this.minute = minute;
        }
    }

    private final double limit;
    private final IntSupplier instances;
    private final Map<Key, Window> windows = new HashMap<>();

    /** @param instances the live backend instances: a balancer spreads one address over all, so each allows its share */
    AddressLimiter(int limit, IntSupplier instances) {
        this.limit = limit;
        this.instances = instances;
    }

    boolean allow(UUID projectId, String ip, double cost, Instant now) {
        if (ip.isEmpty()) {
            return true;
        }
        long minute = now.getEpochSecond() / 60;
        double share = limit / Math.max(1, instances.getAsInt());
        synchronized (windows) {
            Window window = windows.compute(new Key(projectId, ip),
                    (key, known) -> known == null || known.minute != minute ? new Window(minute) : known);
            if (window.count + cost > share) {
                return false;
            }
            window.count += cost;
            return true;
        }
    }

    void prune(Instant now) {
        long minute = now.getEpochSecond() / 60;
        synchronized (windows) {
            windows.values().removeIf(window -> window.minute < minute);
        }
    }
}
