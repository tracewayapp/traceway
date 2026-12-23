package com.tracewayapp.traceway.alerting;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.jdbi.v3.core.Handle;

/**
 * What the {@code slo_burn_rate} and {@code slo_budget_consumed} rules read of an SLO. The SLO domain registers one
 * implementation in its {@code Module.init}; until then no SLO is found.
 */
public interface SloAlertSource {
    /** The columns of a {@code slos} row the rules use. */
    record Slo(int id, UUID projectId, String name, double targetPercent, int windowDays, int bucketMinutes,
               boolean enabled, Instant lastBucketAt, Double budgetRemaining) {}

    /** Good and total events of a window ({@code slo.Window}). */
    record Sums(long good, long total) {}

    /** {@code SLORepository.FindByIdForProject}. */
    Optional<Slo> find(Handle tx, int sloId, UUID projectId);

    /** {@code slo.WindowSums}: the slices of the last {@code length} before {@code now} (telemetry read, no transaction). */
    Sums windowSums(Slo slo, Duration length, Instant now) throws Exception;

    static void register(SloAlertSource source) {
        Holder.source = source;
    }

    static SloAlertSource current() {
        return Holder.source;
    }

    /** {@code notifications.SLODedupToken}: the token of the page an SLO rule opens. */
    static String dedupToken(long sloId) {
        return "slo:" + sloId;
    }

    final class Holder {
        private Holder() {}

        private static volatile SloAlertSource source = new SloAlertSource() {
            @Override
            public Optional<Slo> find(Handle tx, int sloId, UUID projectId) {
                return Optional.empty();
            }

            @Override
            public Sums windowSums(Slo slo, Duration length, Instant now) {
                return new Sums(0, 0);
            }
        };
    }
}
