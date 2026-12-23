package com.tracewayapp.traceway.monitoring;

/** Log ingest counts of the last 30 seconds, one slot per second. */
final class LogVolume {
    record Counts(long received, long accepted, long dropped, long saturated, long failures) {
        static final Counts NONE = new Counts(0, 0, 0, 0, 0);

        Counts plus(Counts o) {
            return new Counts(received + o.received, accepted + o.accepted, dropped + o.dropped,
                    saturated + o.saturated, failures + o.failures);
        }
    }

    private static final int SECONDS = 30;

    private final long[] seconds = new long[SECONDS];
    private final Counts[] slots = new Counts[SECONDS];

    synchronized void add(long second, Counts counts) {
        int i = (int) (second % SECONDS);
        slots[i] = seconds[i] == second && slots[i] != null ? slots[i].plus(counts) : counts;
        seconds[i] = second;
    }

    synchronized Counts lastHalfMinute(long now) {
        Counts total = Counts.NONE;
        for (int i = 0; i < SECONDS; i++) {
            if (slots[i] != null && seconds[i] > now - SECONDS && seconds[i] <= now) {
                total = total.plus(slots[i]);
            }
        }
        return total;
    }
}
