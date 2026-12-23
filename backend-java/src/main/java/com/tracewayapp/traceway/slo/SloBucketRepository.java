package com.tracewayapp.traceway.slo;

import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.telemetry.read.SliBucket;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** slo_buckets: the events of every objective per slice, computed from telemetry that is gone long before its window ends. */
interface SloBucketRepository {
    static SloBucketRepository get() {
        return Repositories.get(SloBucketRepository.class);
    }

    record Slice(UUID projectId, int sloId, SliBucket events) {}

    /** Replaces the slices that are stored already. */
    void upsert(List<Slice> slices, Instant computedAt);

    /** The events of the slices that start from {@code from} and before {@code to}. */
    Events sum(UUID projectId, int sloId, Instant from, Instant to);

    /** The same for a window and for the slices in it from two later times on. */
    Snapshot.Sums sums(UUID projectId, int sloId, Instant from, Instant to, Instant lastSixHours, Instant lastHour);

    List<SliBucket> series(UUID projectId, int sloId, Instant from, Instant to, int intervalMinutes);

    void deleteBySlo(UUID projectId, int sloId);

    void pruneBefore(Instant cutoff);
}
