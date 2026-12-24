package com.tracewayapp.traceway.monitors.api;

import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.monitors.model.CheckIncident;
import com.tracewayapp.traceway.monitors.model.CheckResult;
import com.tracewayapp.traceway.monitors.model.CheckStatus;
import com.tracewayapp.traceway.monitors.model.IncidentUpdate;
import com.tracewayapp.traceway.monitors.model.StatusPage;
import com.tracewayapp.traceway.monitors.model.SyntheticCheck;
import com.tracewayapp.traceway.monitors.store.CheckIncidentRepository;
import com.tracewayapp.traceway.monitors.store.CheckResultRepository;
import com.tracewayapp.traceway.monitors.store.IncidentUpdateRepository;
import com.tracewayapp.traceway.monitors.store.StatusPageRepository;
import com.tracewayapp.traceway.monitors.store.SyntheticCheckRepository;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.io.IOException;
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

/**
 * What visitors of a status page see. Internal details (latencies, error messages, ids) are left out. A page is kept
 * for half a minute, because it reads 90 days of results for anybody who asks; missing pages are not kept, so unknown
 * addresses cannot fill the memory.
 */
@Singleton
public final class PublicStatusPages {
    private static final Duration UPTIME = Duration.ofDays(90);
    private static final int DAY_MINUTES = 1440;
    private static final Duration KEEP = Duration.ofSeconds(30);
    private static final int MAX_CHECK_INCIDENTS = 20;
    private static final int MAX_PAST_INCIDENTS = 30;

    record View(String name, String description, boolean hasLogo, List<Check> checks, List<PastIncident> pastIncidents,
                Instant generatedAt) {}

    record Check(String name, String checkType, String status, Double uptimePct, List<CheckResult.SeriesPoint> days,
                 List<Outage> incidents) {}

    record Outage(Instant startedAt, Instant resolvedAt) {}

    record PastIncident(String title, Instant startedAt, Instant resolvedAt, List<Update> updates) {}

    record Update(String status, String message, Instant createdAt) {}

    private record Kept(View view, Instant until) {}

    private record Page(StatusPage page, List<SyntheticCheck> checks) {}

    /** An incident and the title it has when nobody wrote one. */
    private record Source(CheckIncident incident, String fallbackTitle) {}

    private final Db db;
    private final StatusPageRepository statusPageRepository;
    private final SyntheticCheckRepository syntheticCheckRepository;
    private final CheckResultRepository checkResultRepository;
    private final CheckIncidentRepository checkIncidentRepository;
    private final IncidentUpdateRepository incidentUpdateRepository;
    private final Map<String, Kept> kept = new ConcurrentHashMap<>();

    @Inject
    PublicStatusPages(Db db, StatusPageRepository statusPageRepository, SyntheticCheckRepository syntheticCheckRepository,
            CheckResultRepository checkResultRepository, CheckIncidentRepository checkIncidentRepository,
            IncidentUpdateRepository incidentUpdateRepository) {
        this.db = db;
        this.statusPageRepository = statusPageRepository;
        this.syntheticCheckRepository = syntheticCheckRepository;
        this.checkResultRepository = checkResultRepository;
        this.checkIncidentRepository = checkIncidentRepository;
        this.incidentUpdateRepository = incidentUpdateRepository;
    }

    /** The checks a page shows; none when the stored list cannot be read. */
    static List<Integer> checkIds(StatusPage page) {
        try {
            return Stream.of(RawJson.decode(page.checkIds(), Integer[].class)).filter(Objects::nonNull).toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    /** Builds the page again on the next visit. */
    void refresh(String slug) {
        kept.remove(slug);
    }

    /** Empty for an unknown or private page. */
    Optional<View> find(String slug) {
        Instant now = Instant.now();
        Kept known = kept.get(slug);
        if (known != null && now.isBefore(known.until())) {
            return Optional.of(known.view());
        }
        Optional<View> view = db.<Optional<Page>, RuntimeException>transaction(tx -> statusPageRepository
                .findPublicBySlug(tx, slug)
                .map(page -> new Page(page, checkIds(page).stream()
                        .flatMap(id -> syntheticCheckRepository.findByIdInOrganization(tx, id, page.organizationId()).stream())
                        .toList()))).map(page -> build(page, now));
        view.ifPresent(v -> {
            kept.values().removeIf(old -> now.isAfter(old.until()));
            kept.put(slug, new Kept(v, now.plus(KEEP)));
        });
        return view;
    }

    private View build(Page source, Instant now) {
        StatusPage page = source.page();
        Instant from = now.minus(UPTIME);
        List<Check> checks = new ArrayList<>();
        List<Source> incidents = new ArrayList<>();
        // Short transactions between the telemetry reads: the SQLite main database has one connection.
        for (SyntheticCheck check : source.checks()) {
            List<CheckResult.SeriesPoint> days = checkResultRepository
                    .seriesByCheck(check.projectId(), check.id(), from, now, DAY_MINUTES);
            List<CheckIncident> found = db.transaction(tx -> checkIncidentRepository.findByCheckSince(tx, check.id(), from));
            checks.add(view(check, days, found));
            found.forEach(incident -> incidents.add(new Source(incident, check.name() + " is down")));
        }
        db.transaction(tx -> checkIncidentRepository.findByStatusPageSince(tx, page.id(), from))
                .forEach(incident -> incidents.add(new Source(incident, " is down")));
        return new View(page.name(), page.description(), !page.logoKey().isEmpty(), checks, pastIncidents(incidents), now);
    }

    private static Check view(SyntheticCheck check, List<CheckResult.SeriesPoint> days, List<CheckIncident> incidents) {
        long up = days.stream().mapToLong(CheckResult.SeriesPoint::up).sum();
        long measured = days.stream().mapToLong(day -> day.total() - day.missed()).sum();
        return new Check(check.name(), check.checkType(), check.enabled() ? check.currentStatus() : CheckStatus.UNKNOWN,
                measured > 0 ? (double) up / measured * 100 : null,
                days.stream().map(day -> new CheckResult.SeriesPoint(day.bucket(), day.total(), day.up(), day.missed(), 0, 0)).toList(),
                incidents.stream().limit(MAX_CHECK_INCIDENTS).map(i -> new Outage(i.startedAt(), i.resolvedAt())).toList());
    }

    private List<PastIncident> pastIncidents(List<Source> all) {
        List<Source> latest = all.stream()
                .sorted(Comparator.comparing((Source s) -> s.incident().startedAt()).thenComparing(s -> s.incident().id()).reversed())
                .limit(MAX_PAST_INCIDENTS).toList();
        List<Integer> ids = latest.stream().map(s -> s.incident().id()).toList();
        Map<Integer, List<Update>> updates = db.<List<IncidentUpdate>, RuntimeException>transaction(
                        tx -> incidentUpdateRepository.findByIncidentIds(tx, ids)).stream()
                .collect(Collectors.groupingBy(IncidentUpdate::incidentId,
                        Collectors.mapping(u -> new Update(u.status(), u.message(), u.createdAt()), Collectors.toList())));
        return latest.stream().map(s -> new PastIncident(s.incident().title().isEmpty() ? s.fallbackTitle() : s.incident().title(),
                s.incident().startedAt(), s.incident().resolvedAt(), updates.getOrDefault(s.incident().id(), List.of()))).toList();
    }
}
