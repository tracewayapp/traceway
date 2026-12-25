package com.tracewayapp.traceway.services.synthetics;

import com.tracewayapp.traceway.dto.synthetics.PublicStatusPageResponse;
import com.tracewayapp.traceway.dto.synthetics.PublicStatusPageResponse.Check;
import com.tracewayapp.traceway.dto.synthetics.PublicStatusPageResponse.Outage;
import com.tracewayapp.traceway.dto.synthetics.PublicStatusPageResponse.PastIncident;
import com.tracewayapp.traceway.dto.synthetics.PublicStatusPageResponse.Update;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.synthetics.CheckIncident;
import com.tracewayapp.traceway.models.synthetics.CheckResult;
import com.tracewayapp.traceway.models.synthetics.CheckStatus;
import com.tracewayapp.traceway.models.synthetics.IncidentUpdate;
import com.tracewayapp.traceway.models.synthetics.StatusPage;
import com.tracewayapp.traceway.models.synthetics.SyntheticCheck;
import com.tracewayapp.traceway.repositories.telemetry.CheckResultRepository;
import com.tracewayapp.traceway.repositories.transactional.CheckIncidentRepository;
import com.tracewayapp.traceway.repositories.transactional.IncidentUpdateRepository;
import com.tracewayapp.traceway.repositories.transactional.StatusPageRepository;
import com.tracewayapp.traceway.repositories.transactional.SyntheticCheckRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;

/**
 * What visitors of a status page see. Internal details (latencies, error messages, ids) are left out. A page is kept
 * for half a minute, because it reads 90 days of results for anybody who asks; missing pages are not kept, so unknown
 * addresses cannot fill the memory.
 */
@Service
public class PublicStatusPages {
    private static final Duration UPTIME = Duration.ofDays(90);
    private static final int DAY_MINUTES = 1440;
    private static final Duration KEEP = Duration.ofSeconds(30);
    private static final int MAX_CHECK_INCIDENTS = 20;
    private static final int MAX_PAST_INCIDENTS = 30;
    private static final Comparator<Source> NEWEST_FIRST = Comparator.comparing((Source source) -> source.incident().startedAt())
            .thenComparing(source -> source.incident().id()).reversed();

    private record Kept(PublicStatusPageResponse view, Instant until) {}

    /** An incident and the title it has when nobody wrote one. */
    private record Source(CheckIncident incident, String fallbackTitle) {
        String title() {
            return incident.title().isEmpty() ? fallbackTitle : incident.title();
        }
    }

    private final StatusPageRepository statusPageRepository;
    private final SyntheticCheckRepository syntheticCheckRepository;
    private final CheckResultRepository checkResultRepository;
    private final CheckIncidentRepository checkIncidentRepository;
    private final IncidentUpdateRepository incidentUpdateRepository;
    private final Map<String, Kept> kept = new ConcurrentHashMap<>();

    PublicStatusPages(StatusPageRepository statusPageRepository, SyntheticCheckRepository syntheticCheckRepository,
            CheckResultRepository checkResultRepository, CheckIncidentRepository checkIncidentRepository,
            IncidentUpdateRepository incidentUpdateRepository) {
        this.statusPageRepository = statusPageRepository;
        this.syntheticCheckRepository = syntheticCheckRepository;
        this.checkResultRepository = checkResultRepository;
        this.checkIncidentRepository = checkIncidentRepository;
        this.incidentUpdateRepository = incidentUpdateRepository;
    }

    /** The checks a page shows; none when the stored list cannot be read. */
    public static List<Integer> checkIds(StatusPage page) {
        try {
            return Stream.of(RawJson.decode(page.checkIds(), Integer[].class)).filter(Objects::nonNull).toList();
        } catch (JacksonException e) {
            return List.of();
        }
    }

    /** Builds the page again on the next visit. */
    public void refresh(String slug) {
        kept.remove(slug);
    }

    /** Empty for an unknown or private page. */
    public Optional<PublicStatusPageResponse> find(String slug) {
        if (!slug.matches(StatusPage.SLUG)) {
            return Optional.empty();
        }
        Instant now = Instant.now();
        Kept known = kept.get(slug);
        if (known != null && now.isBefore(known.until())) {
            return Optional.of(known.view());
        }
        Optional<PublicStatusPageResponse> found = statusPageRepository.findPublicBySlug(slug).map(page -> build(page, now));
        found.ifPresent(view -> {
            kept.values().removeIf(old -> now.isAfter(old.until()));
            kept.put(slug, new Kept(view, now.plus(KEEP)));
        });
        return found;
    }

    private PublicStatusPageResponse build(StatusPage page, Instant now) {
        Instant from = now.minus(UPTIME);
        List<Check> checks = new ArrayList<>();
        List<Source> incidents = new ArrayList<>();
        for (SyntheticCheck check : checksOf(page)) {
            List<CheckResult.SeriesPoint> days = checkResultRepository
                    .seriesByCheck(check.projectId(), check.id(), from, now, DAY_MINUTES);
            List<CheckIncident> found = checkIncidentRepository.findByCheckSince(check.id(), from);
            checks.add(view(check, days, found));
            found.forEach(incident -> incidents.add(new Source(incident, check.name() + " is down")));
        }
        checkIncidentRepository.findByStatusPageSince(page.id(), from)
                .forEach(incident -> incidents.add(new Source(incident, " is down")));
        return new PublicStatusPageResponse(page.name(), page.description(), !page.logoKey().isEmpty(), checks,
                pastIncidents(incidents), now);
    }

    private List<SyntheticCheck> checksOf(StatusPage page) {
        return checkIds(page).stream()
                .flatMap(id -> syntheticCheckRepository.findByIdInOrganization(id, page.organizationId()).stream()).toList();
    }

    private static Check view(SyntheticCheck check, List<CheckResult.SeriesPoint> days, List<CheckIncident> incidents) {
        long up = days.stream().mapToLong(CheckResult.SeriesPoint::up).sum();
        long measured = days.stream().mapToLong(day -> day.total() - day.missed()).sum();
        return new Check(check.name(), check.checkType(), check.enabled() ? check.currentStatus() : CheckStatus.UNKNOWN,
                measured > 0 ? (double) up / measured * 100 : null, days.stream().map(PublicStatusPages::withoutLatency).toList(),
                incidents.stream().limit(MAX_CHECK_INCIDENTS)
                        .map(incident -> new Outage(incident.startedAt(), incident.resolvedAt())).toList());
    }

    private static CheckResult.SeriesPoint withoutLatency(CheckResult.SeriesPoint day) {
        return new CheckResult.SeriesPoint(day.bucket(), day.total(), day.up(), day.missed(), 0, 0);
    }

    private List<PastIncident> pastIncidents(List<Source> all) {
        List<Source> latest = all.stream().sorted(NEWEST_FIRST).limit(MAX_PAST_INCIDENTS).toList();
        List<Integer> ids = latest.stream().map(source -> source.incident().id()).toList();
        Map<Integer, List<Update>> updates = incidentUpdateRepository.findByIncidentIds(ids).stream()
                .collect(Collectors.groupingBy(IncidentUpdate::incidentId,
                        Collectors.mapping(PublicStatusPages::view, Collectors.toList())));
        return latest.stream().map(source -> new PastIncident(source.title(), source.incident().startedAt(),
                source.incident().resolvedAt(), updates.getOrDefault(source.incident().id(), List.of()))).toList();
    }

    private static Update view(IncidentUpdate update) {
        return new Update(update.status(), update.message(), update.createdAt());
    }
}
