package com.tracewayapp.traceway.slo;

import com.tracewayapp.traceway.alerting.SloAlertSource;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.jdbi.v3.core.Handle;

/** What the alert rules on an objective read. */
@Singleton
final class AlertSource implements SloAlertSource {
    private final SloRepository sloRepository;
    private final SloBucketRepository sloBucketRepository;

    @Inject
    AlertSource(SloRepository sloRepository, SloBucketRepository sloBucketRepository) {
        this.sloRepository = sloRepository;
        this.sloBucketRepository = sloBucketRepository;
    }

    @Override
    public Optional<SloAlertSource.Slo> find(Handle tx, int sloId, UUID projectId) {
        return sloRepository.findByIdForProject(tx, sloId, projectId).map(slo -> new SloAlertSource.Slo(slo.id(),
                slo.projectId(), slo.name(), slo.targetPercent(), slo.windowDays(), slo.bucketMinutes(), slo.enabled(),
                slo.lastBucketAt(), slo.budgetRemaining()));
    }

    @Override
    public Sums windowSums(SloAlertSource.Slo slo, Duration length, Instant now) {
        Instant to = Computation.floor(now, Duration.ofMinutes(Math.max(1, slo.bucketMinutes())));
        Events events = sloBucketRepository.sum(slo.projectId(), slo.id(), to.minus(length), to);
        return new Sums(events.good(), events.total());
    }
}
