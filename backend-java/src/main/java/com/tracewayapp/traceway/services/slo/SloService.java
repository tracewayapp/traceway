package com.tracewayapp.traceway.services.slo;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.AfterCommit;
import com.tracewayapp.traceway.dto.slo.SloPreviewRequest;
import com.tracewayapp.traceway.dto.slo.SloPreviewResponse;
import com.tracewayapp.traceway.dto.slo.SloRequest;
import com.tracewayapp.traceway.dto.slo.SloSeriesRequest;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.notifications.NotificationRuleWithChannel;
import com.tracewayapp.traceway.models.slo.Events;
import com.tracewayapp.traceway.models.slo.SliDefinition;
import com.tracewayapp.traceway.models.slo.Slo;
import com.tracewayapp.traceway.models.telemetry.SliBucket;
import com.tracewayapp.traceway.query.api.ClientWatch;
import com.tracewayapp.traceway.query.promql.engine.Interruption;
import com.tracewayapp.traceway.repositories.telemetry.DeadlineExceededException;
import com.tracewayapp.traceway.repositories.telemetry.SloBucketRepository;
import com.tracewayapp.traceway.repositories.transactional.NotificationRuleRepository;
import com.tracewayapp.traceway.repositories.transactional.SloRepository;
import com.tracewayapp.traceway.repositories.transactional.SyntheticCheckRepository;
import com.tracewayapp.traceway.services.notifications.Cooldowns;
import com.tracewayapp.traceway.services.notifications.RuleConfigs;
import com.tracewayapp.traceway.services.notifications.SloAlertSource;
import com.tracewayapp.traceway.services.oncall.Pager;
import com.tracewayapp.traceway.services.telemetry.RecentRange;
import com.tracewayapp.traceway.validation.RequestValidator;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** What members do with the objectives of a project; {@link SloWorker} computes them. */
@Service
public class SloService {
    private static final Duration PREVIEW_WINDOW = Duration.ofHours(24);
    private static final Duration MAX_SERIES_RANGE = Duration.ofDays(91);
    private static final int DEFAULT_INTERVAL = 60;
    private static final int MAX_INTERVAL = 1440;
    private static final int MAX_SERIES_POINTS = 2000;

    private final SloRepository sloRepository;
    private final SloBucketRepository sloBucketRepository;
    private final NotificationRuleRepository notificationRuleRepository;
    private final SyntheticCheckRepository syntheticCheckRepository;
    private final SliceReader sliceReader;
    private final SloWorker sloWorker;
    private final Pager pager;
    private final Cooldowns cooldowns;
    private final RequestValidator requestValidator;

    SloService(SloRepository sloRepository, SloBucketRepository sloBucketRepository,
            NotificationRuleRepository notificationRuleRepository, SyntheticCheckRepository syntheticCheckRepository,
            SliceReader sliceReader, SloWorker sloWorker, Pager pager, Cooldowns cooldowns,
            RequestValidator requestValidator) {
        this.sloRepository = sloRepository;
        this.sloBucketRepository = sloBucketRepository;
        this.notificationRuleRepository = notificationRuleRepository;
        this.syntheticCheckRepository = syntheticCheckRepository;
        this.sliceReader = sliceReader;
        this.sloWorker = sloWorker;
        this.pager = pager;
        this.cooldowns = cooldowns;
        this.requestValidator = requestValidator;
    }

    public List<Slo> list(UUID projectId) {
        return sloRepository.findByProject(projectId);
    }

    public Slo get(UUID projectId, int id) {
        return sloRepository.findByIdForProject(id, projectId).orElseThrow(() -> ApiException.notFound("SLO not found"));
    }

    public int countBreached(UUID projectId) {
        return sloRepository.countBreachedByProject(projectId);
    }

    /** The alert rules that watch an objective. */
    public List<NotificationRuleWithChannel> rules(UUID projectId, int id) {
        return notificationRuleRepository.findByProjectWithChannel(projectId).stream()
                .filter(rule -> RuleConfigs.sloTarget(rule.ruleType(), rule.config()) == id).toList();
    }

    @Transactional
    public Slo create(UUID projectId, int userId, SloRequest request) {
        Slo draft = Slo.created(projectId, request.name(), request.description(), indicator(projectId, request),
                request.targetPercent(), request.windowDays(), request.enabled() == null || request.enabled(), userId);
        Slo slo = draft.withId(sloRepository.create(draft));
        AfterCommit.run(sloWorker::wake);
        return slo;
    }

    /** An objective that measures something else from now on forgets its history; another target or window keeps it. */
    @Transactional
    public Slo update(UUID projectId, int id, SloRequest request) {
        Slo before = get(projectId, id);
        requestValidator.check(request);
        SliDefinition sli = indicator(projectId, request);
        Slo edited = before.edited(request.name(), request.description(), sli, request.targetPercent(), request.windowDays(),
                request.enabled() == null ? before.enabled() : request.enabled());
        sloRepository.update(edited);
        if (!SliDefinitions.isMeasuredBy(sli, before)) {
            sloRepository.resetHistory(id, edited.updatedAt());
        }
        AfterCommit.run(sloWorker::wake);
        return get(projectId, id);
    }

    private SliDefinition indicator(UUID projectId, SloRequest request) {
        SliDefinition sli = SliDefinitions.checked(request.sliKind(), request.sliConfig(), request.bucketMinutes());
        for (int monitor : SliDefinitions.monitors(sli)) {
            if (syntheticCheckRepository.findByIdForProject(monitor, projectId).isEmpty()) {
                throw ApiException.invalid("Monitor " + monitor + " was not found in this project.");
            }
        }
        return sli;
    }

    /** Deletes an objective with the rules that watch it and resolves the pages they opened. */
    @Transactional
    public void delete(UUID projectId, int id) {
        Slo slo = get(projectId, id);
        for (NotificationRuleWithChannel rule : rules(projectId, id)) {
            pager.resolveRulePage(rule.id(), SloAlertSource.dedupToken(id));
            notificationRuleRepository.delete(rule.id());
            cooldowns.clearRule(rule.id());
        }
        sloRepository.delete(id, slo.projectId());
        AfterCommit.run(() -> deleteBuckets(projectId, id));
    }

    /** The buckets nobody asks for any more are in the way of nothing, so failing to delete them does not fail the request. */
    private void deleteBuckets(UUID projectId, int id) {
        try {
            sloBucketRepository.deleteBySlo(projectId, id);
        } catch (RuntimeException e) {
            Log.error("failed to delete buckets of deleted SLO " + id, e);
        }
    }

    /** The events of an objective over time, in as many points as a chart can show. */
    public List<SliBucket> series(UUID projectId, int id, SloSeriesRequest request) {
        RecentRange range = RecentRange.of(request.fromDate(), request.toDate());
        Instant start = range.from();
        Instant end = range.to();
        if (!end.isAfter(start)) {
            throw ApiException.invalid("toDate must be after fromDate.");
        }
        start = Computation.later(start, end.minus(MAX_SERIES_RANGE));
        int wanted = request.intervalMinutes() < 1 ? DEFAULT_INTERVAL : Math.min(request.intervalMinutes(), MAX_INTERVAL);
        double minutes = Duration.between(start, end).toNanos() / 60e9;
        int interval = Math.max(wanted, (int) ((minutes + MAX_SERIES_POINTS - 1) / MAX_SERIES_POINTS));
        return sloBucketRepository.series(projectId, id, start, end, interval);
    }

    /** Computes an indicator over the last day without saving anything. Stops when the client is gone. */
    public SloPreviewResponse preview(UUID projectId, SloPreviewRequest request, BooleanSupplier clientGone) {
        SliDefinition sli = SliDefinitions.checked(request.sliKind(), request.sliConfig(), request.bucketMinutes());
        Instant to = Computation.floor(Instant.now(), Duration.ofMinutes(sli.bucketMinutes()));
        Instant from = to.minus(PREVIEW_WINDOW);
        Slo draft = Slo.draft(projectId, sli, to);
        try {
            Events events = ClientWatch.reads(clientGone, Interruption.untilCanceled(), () -> slices(draft, from, to)).stream()
                    .map(slice -> new Events(slice.good(), slice.total())).reduce(new Events(0, 0), Events::plus);
            Double share = events.sli();
            return new SloPreviewResponse(from, events.good(), share == null ? null : (Double) (share * 100), to, events.total());
        } catch (SliQuery.ProblemException e) {
            throw ApiException.invalid(e.getMessage());
        } catch (DeadlineExceededException e) {
            throw new ApiException(504, "SLO preview timed out.");
        }
    }

    private List<SliBucket> slices(Slo slo, Instant from, Instant to) {
        try {
            return sliceReader.read(slo, from, to);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
