package com.tracewayapp.traceway.dto.slo;

import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.slo.Slo;
import java.time.Instant;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** An objective with the snapshot of its last computation, whose values are null before the first. */
public record SloResponse(int id, UUID projectId, String name, String description, String sliKind, RawJson sliConfig, double targetPercent,
        int windowDays, int bucketMinutes, boolean enabled, String status, @Nullable Double currentSli,
        @Nullable Double budgetRemaining, @Nullable Double burnRate1h, @Nullable Double burnRate6h, @Nullable Instant computedAt,
        @Nullable Instant historyFrom, @Nullable Instant lastBucketAt, @Nullable Instant sliSince, int revision,
        @Nullable Integer createdBy, Instant createdAt, Instant updatedAt) {

    public static SloResponse of(Slo slo) {
        return new SloResponse(slo.id(), slo.projectId(), slo.name(), slo.description(), slo.sliKind(), slo.sliConfig(),
                slo.targetPercent(), slo.windowDays(), slo.bucketMinutes(), slo.enabled(), slo.status(), slo.currentSli(),
                slo.budgetRemaining(), slo.burnRate1h(), slo.burnRate6h(), slo.computedAt(), slo.historyFrom(),
                slo.lastBucketAt(), slo.sliSince(), slo.revision(), slo.createdBy(), slo.createdAt(), slo.updatedAt());
    }
}
