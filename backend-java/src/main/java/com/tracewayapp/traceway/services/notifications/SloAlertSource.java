package com.tracewayapp.traceway.services.notifications;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/** What the {@code slo_burn_rate} and {@code slo_budget_consumed} rules read of an SLO. */
public interface SloAlertSource {
    /** The columns of a {@code slos} row the rules use. */
    record Slo(int id, UUID projectId, String name, double targetPercent, int windowDays, int bucketMinutes,
               boolean enabled, Instant lastBucketAt, Double budgetRemaining) {}

    /** Good and total events of a window. */
    record Sums(long good, long total) {}

    Optional<Slo> find(int sloId, UUID projectId);

    /** The slices of the last {@code length} before {@code now}: a telemetry read, not for a transaction. */
    Sums windowSums(Slo slo, Duration length, Instant now) throws Exception;

    /** The token of the page an SLO rule opens. */
    static String dedupToken(long sloId) {
        return "slo:" + sloId;
    }
}
