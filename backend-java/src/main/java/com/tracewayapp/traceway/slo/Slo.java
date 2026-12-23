package com.tracewayapp.traceway.slo;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.tracewayapp.traceway.json.RawJson;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/**
 * A service level objective with the snapshot of its last computation.
 *
 * @param targetPercent the share of events that must be good
 * @param historyFrom   how far back its slices have been computed; it reaches the start of the window step by step
 * @param sliSince      since when this definition applies: a slice without data before it does not count as bad
 * @param gapFrom       with {@code gapTo}, slices missed while no worker ran, still to be computed
 * @param revision      moves with every edit, so that a snapshot of the definition before is refused
 */
public record Slo(int id, UUID projectId, String name, String description, String sliKind, RawJson sliConfig,
                  double targetPercent, int windowDays, int bucketMinutes, boolean enabled, String status, Double currentSli,
                  Double budgetRemaining, Double burnRate1h, Double burnRate6h, Instant computedAt, Instant historyFrom,
                  Instant lastBucketAt, Instant sliSince, @JsonIgnore Instant gapFrom, @JsonIgnore Instant gapTo, int revision,
                  Integer createdBy, Instant createdAt, Instant updatedAt) {

    static final String OK = "ok";
    static final String BREACHED = "breached";
    static final String NO_DATA = "no_data";

    /** An objective nothing has been computed for. */
    static Slo created(UUID projectId, String name, String description, SliDefinition sli, double targetPercent, int windowDays,
                       boolean enabled, Integer createdBy) {
        Instant now = Instant.now();
        return new Slo(0, projectId, name, description, sli.kind(), sli.config(), targetPercent, windowDays, sli.bucketMinutes(),
                enabled, NO_DATA, null, null, null, null, null, null, null, now, null, null, 0, createdBy, now, now);
    }

    /** What a preview computes: a definition as if it had been saved at a time. */
    static Slo draft(UUID projectId, SliDefinition sli, Instant since) {
        return new Slo(0, projectId, "", "", sli.kind(), sli.config(), 0, 0, sli.bucketMinutes(), false, "", null, null, null,
                null, null, null, null, since, null, null, 0, null, since, since);
    }

    Slo withId(int id) {
        return new Slo(id, projectId, name, description, sliKind, sliConfig, targetPercent, windowDays, bucketMinutes, enabled,
                status, currentSli, budgetRemaining, burnRate1h, burnRate6h, computedAt, historyFrom, lastBucketAt, sliSince,
                gapFrom, gapTo, revision, createdBy, createdAt, updatedAt);
    }

    Slo edited(String name, String description, SliDefinition sli, double targetPercent, int windowDays, boolean enabled) {
        return new Slo(id, projectId, name, description, sli.kind(), sli.config(), targetPercent, windowDays, sli.bucketMinutes(),
                enabled, status, currentSli, budgetRemaining, burnRate1h, burnRate6h, computedAt, historyFrom, lastBucketAt,
                sliSince, gapFrom, gapTo, revision, createdBy, createdAt, Instant.now());
    }

    double target() {
        return targetPercent / 100;
    }

    int sliceMinutes() {
        return Math.max(1, bucketMinutes);
    }

    Duration slice() {
        return Duration.ofMinutes(sliceMinutes());
    }

    Duration window() {
        return Duration.ofDays(windowDays);
    }

    Instant missingCountsFrom() {
        return sliSince != null ? sliSince : createdAt;
    }
}
