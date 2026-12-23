package com.tracewayapp.traceway.slo;

import com.tracewayapp.traceway.alerting.SloAlertSource;
import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.ops.health.SloHealth;
import com.tracewayapp.traceway.telemetry.read.SliReads;
import com.tracewayapp.traceway.telemetry.read.SqliteSliReads;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.jdbi.v3.core.Handle;

/** The SLO domain as the rest of the server sees it. */
public final class Slos {
    private static volatile SloWorker worker;

    private Slos() {}

    public static void init(Config config) {
        Repositories.register(SloRepository.class, new SqlSloRepository());
        if (Db.storage() == Storage.SQLITE) {
            Repositories.register(SloBucketRepository.class, new SqliteSloBucketRepository());
            Repositories.register(SliReads.class, new SqliteSliReads());
        }
        SloAlertSource.register(new AlertSource());
        SloWorker created = new SloWorker(config);
        worker = created;
        Repositories.register(SloHealth.Source.class, created::health);
    }

    public static void start() {
        worker.start();
    }

    public static void stop() {
        worker.stop();
    }

    /** Computes now instead of at the next poll. */
    static void wake() {
        worker.wake();
    }

    private static final class AlertSource implements SloAlertSource {
        @Override
        public Optional<SloAlertSource.Slo> find(Handle tx, int sloId, UUID projectId) {
            return SloRepository.get().findByIdForProject(tx, sloId, projectId).map(slo -> new SloAlertSource.Slo(slo.id(),
                    slo.projectId(), slo.name(), slo.targetPercent(), slo.windowDays(), slo.bucketMinutes(), slo.enabled(),
                    slo.lastBucketAt(), slo.budgetRemaining()));
        }

        @Override
        public Sums windowSums(SloAlertSource.Slo slo, Duration length, Instant now) {
            Instant to = Computation.floor(now, Duration.ofMinutes(Math.max(1, slo.bucketMinutes())));
            Events events = SloBucketRepository.get().sum(slo.projectId(), slo.id(), to.minus(length), to);
            return new Sums(events.good(), events.total());
        }
    }
}
