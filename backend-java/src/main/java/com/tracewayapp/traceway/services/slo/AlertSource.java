package com.tracewayapp.traceway.services.slo;

import com.tracewayapp.traceway.models.slo.Events;
import com.tracewayapp.traceway.repositories.telemetry.SloBucketRepository;
import com.tracewayapp.traceway.repositories.transactional.SloRepository;
import com.tracewayapp.traceway.services.notifications.SloAlertSource;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;

/** What the alert rules on an objective read. */
@Service
public class AlertSource implements SloAlertSource {
    private final SloRepository sloRepository;
    private final SloBucketRepository sloBucketRepository;

    AlertSource(SloRepository sloRepository, SloBucketRepository sloBucketRepository) {
        this.sloRepository = sloRepository;
        this.sloBucketRepository = sloBucketRepository;
    }

    @Override
    public Optional<SloAlertSource.Slo> find(int sloId, UUID projectId) {
        return sloRepository.findByIdForProject(sloId, projectId).map(slo -> new SloAlertSource.Slo(slo.id(),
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
