package com.tracewayapp.traceway.services.slo;

import com.tracewayapp.traceway.models.slo.Events;
import com.tracewayapp.traceway.models.slo.Slo;
import com.tracewayapp.traceway.models.slo.Snapshot;
import com.tracewayapp.traceway.models.telemetry.SliBucket;
import com.tracewayapp.traceway.repositories.telemetry.SloBucketRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The events in the window of every objective, without adding up 90 days of slices on every tick.
 *
 * <p>The window is split at an anchor. The sum before it is kept in memory and only loses the slices that slide out of the
 * window; the part after it, where late data lands, is read every time. A write before the anchor, an edit or a snapshot of
 * another instance forces a full read, and so does an hour without one.
 */
final class WindowSums {
    private static final Duration REFRESH = Duration.ofHours(1);
    private static final Duration SIX_HOURS = Duration.ofHours(6);

    /** @param computedAt the snapshot this belongs to */
    record Kept(int revision, Instant computedAt, Instant anchor, Instant windowStart, Events stable) {}

    /** @param full whether the whole window was read */
    record Read(Snapshot.Sums sums, Kept kept, boolean full) {}

    private final SloBucketRepository sloBucketRepository;
    private final Map<Integer, Kept> kept = new ConcurrentHashMap<>();

    WindowSums(SloBucketRepository sloBucketRepository) {
        this.sloBucketRepository = sloBucketRepository;
    }

    Read read(Slo slo, Computation computed, Instant now) {
        Instant lastClosed = computed.progress().lastClosed();
        Instant windowStart = computed.windowStart();
        Kept before = kept.get(slo.id());
        boolean full = before == null || isStale(before, slo, computed, now);
        Instant anchor;
        Events stable;
        if (full) {
            anchor = Computation.later(Computation.floor(lastClosed.minus(recent(slo)), slo.slice()), windowStart);
            stable = sum(slo, windowStart, anchor);
        } else {
            anchor = before.anchor;
            stable = windowStart.isAfter(before.windowStart)
                    ? before.stable.minus(sum(slo, before.windowStart, windowStart)) : before.stable;
        }
        Snapshot.Sums recent = sloBucketRepository.sums(slo.projectId(), slo.id(), anchor, lastClosed,
                lastClosed.minus(SIX_HOURS), lastClosed.minus(Duration.ofHours(1)));
        return new Read(new Snapshot.Sums(stable.plus(recent.window()), recent.lastSixHours(), recent.lastHour()),
                new Kept(slo.revision(), now, anchor, windowStart, stable), full);
    }

    private static boolean isStale(Kept before, Slo slo, Computation computed, Instant now) {
        Instant lastClosed = computed.progress().lastClosed();
        boolean wroteBeforeAnchor = computed.slices().stream().map(SliBucket::bucket).anyMatch(at -> at.isBefore(before.anchor));
        return before.revision != slo.revision()
                || slo.computedAt() == null || !sameInstant(before.computedAt, slo.computedAt())
                || computed.windowStart().isBefore(before.windowStart)
                || wroteBeforeAnchor
                || lastClosed.minus(SIX_HOURS).isBefore(before.anchor)
                || Duration.between(before.anchor, lastClosed).compareTo(recent(slo).plus(REFRESH.multipliedBy(2))) > 0
                || Schedule.passDue(slo.id(), REFRESH, slo.computedAt(), now);
    }

    /** The database may keep a time less exactly than memory does. */
    private static boolean sameInstant(Instant a, Instant b) {
        return Duration.between(a, b).abs().compareTo(Duration.ofMillis(1)) < 0;
    }

    /** What the passes for late data can still change. */
    private static Duration recent(Slo slo) {
        return slo.sliKind().equals("session") ? Schedule.CRASH_HORIZON.plusHours(1) : Duration.ofHours(7);
    }

    private Events sum(Slo slo, Instant from, Instant to) {
        return sloBucketRepository.sum(slo.projectId(), slo.id(), from, to);
    }

    void keep(int sloId, Kept sums) {
        kept.put(sloId, sums);
    }

    void forget(int sloId) {
        kept.remove(sloId);
    }

    void retain(Set<Integer> sloIds) {
        kept.keySet().retainAll(sloIds);
    }
}
