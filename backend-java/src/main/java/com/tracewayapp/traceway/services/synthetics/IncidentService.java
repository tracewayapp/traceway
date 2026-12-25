package com.tracewayapp.traceway.services.synthetics;

import com.tracewayapp.traceway.db.AfterCommit;
import com.tracewayapp.traceway.dto.PageRequest;
import com.tracewayapp.traceway.dto.synthetics.IncidentCreateRequest;
import com.tracewayapp.traceway.dto.synthetics.IncidentEditRequest;
import com.tracewayapp.traceway.dto.synthetics.IncidentUpdateRequest;
import com.tracewayapp.traceway.dto.synthetics.OrganizationIncidentResponse;
import com.tracewayapp.traceway.dto.synthetics.StatusPageIncidentsResponse;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.synthetics.CheckIncident;
import com.tracewayapp.traceway.models.synthetics.IncidentUpdate;
import com.tracewayapp.traceway.models.synthetics.StatusPage;
import com.tracewayapp.traceway.repositories.transactional.CheckIncidentRepository;
import com.tracewayapp.traceway.repositories.transactional.IncidentUpdateRepository;
import com.tracewayapp.traceway.repositories.transactional.StatusPageRepository;
import com.tracewayapp.traceway.util.TimeText;
import com.tracewayapp.traceway.validation.RequestValidator;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * What members do with the incidents of an organization. Their titles and timelines are public on its status pages; a monitor
 * opens and resolves its own incidents, whose times nobody can change.
 */
@Service
public class IncidentService {
    private static final Duration RECENT = Duration.ofDays(90);
    private static final int LIST_LIMIT = 200;

    private final CheckIncidentRepository checkIncidentRepository;
    private final IncidentUpdateRepository incidentUpdateRepository;
    private final StatusPageRepository statusPageRepository;
    private final IncidentViews incidentViews;
    private final PublicStatusPages publicStatusPages;
    private final RequestValidator requestValidator;

    IncidentService(CheckIncidentRepository checkIncidentRepository, IncidentUpdateRepository incidentUpdateRepository,
            StatusPageRepository statusPageRepository, IncidentViews incidentViews, PublicStatusPages publicStatusPages,
            RequestValidator requestValidator) {
        this.checkIncidentRepository = checkIncidentRepository;
        this.incidentUpdateRepository = incidentUpdateRepository;
        this.statusPageRepository = statusPageRepository;
        this.incidentViews = incidentViews;
        this.publicStatusPages = publicStatusPages;
        this.requestValidator = requestValidator;
    }

    public List<OrganizationIncidentResponse> recent(int organizationId) {
        return incidentViews.ofOrganization(checkIncidentRepository
                .findRecentByOrganization(organizationId, Instant.now().minus(RECENT), LIST_LIMIT));
    }

    /** The incidents recorded on a status page and those of the monitors it shows. */
    public StatusPageIncidentsResponse ofStatusPage(int organizationId, int statusPageId, PageRequest page) {
        StatusPage statusPage = statusPage(organizationId, statusPageId);
        List<Integer> checkIds = PublicStatusPages.checkIds(statusPage);
        List<OrganizationIncidentResponse> incidents = incidentViews.ofOrganization(checkIncidentRepository
                .findByStatusPage(statusPageId, checkIds, page.pageSize(), page.offset()));
        return StatusPageIncidentsResponse.of(statusPage, incidents, page,
                checkIncidentRepository.countByStatusPage(statusPageId, checkIds));
    }

    private StatusPage statusPage(int organizationId, int id) {
        return statusPageRepository.findByIdForOrganization(id, organizationId)
                .orElseThrow(() -> ApiException.notFound("Status page not found"));
    }

    public CheckIncident get(int organizationId, int id) {
        return checkIncidentRepository.findByIdInOrganization(id, organizationId)
                .orElseThrow(() -> ApiException.notFound("Incident not found"));
    }

    public List<IncidentUpdate> timeline(int id) {
        return incidentUpdateRepository.findByIncident(id);
    }

    @Transactional
    public CheckIncident create(int organizationId, int statusPageId, int userId, IncidentCreateRequest request) {
        statusPage(organizationId, statusPageId);
        requestValidator.check(request);
        Instant startedAt = request.startedAt().isEmpty() ? Instant.now() : startTime(request.startedAt());
        Instant resolvedAt = request.resolvedAt().isEmpty() ? null : endTime(request.resolvedAt());
        requireOrder(startedAt, resolvedAt);
        CheckIncident draft = CheckIncident.recorded(statusPageId, request.title(), startedAt, resolvedAt);
        CheckIncident incident = draft.withId(checkIncidentRepository.open(draft));
        incidentUpdateRepository.create(new IncidentUpdate(0, incident.id(),
                resolvedAt == null ? IncidentUpdate.INVESTIGATING : IncidentUpdate.RESOLVED, request.message(), userId,
                Objects.requireNonNullElse(resolvedAt, startedAt)));
        refreshStatusPages(organizationId);
        return incident;
    }

    @Transactional
    public CheckIncident update(int organizationId, int id, int userId, IncidentEditRequest request) {
        CheckIncident saved = get(organizationId, id);
        requestValidator.check(request);
        if (saved.manual() && request.title().isEmpty()) {
            throw ApiException.invalid("Title is required.");
        }
        if (!saved.manual() && request.changesTimes()) {
            throw ApiException.invalid("Start and resolve times of auto-detected incidents are managed by the monitor.");
        }
        CheckIncident incident = edited(saved, request);
        checkIncidentRepository.updateTitle(id, incident.title());
        if (request.changesTimes()) {
            checkIncidentRepository.updateManualTimes(id, incident.startedAt(), incident.resolvedAt());
            if (saved.resolvedAt() != null && incident.resolvedAt() == null) {
                incidentUpdateRepository.create(
                        new IncidentUpdate(0, id, IncidentUpdate.INVESTIGATING, "", userId, Instant.now()));
            }
        }
        refreshStatusPages(organizationId);
        return incident;
    }

    private static CheckIncident edited(CheckIncident saved, IncidentEditRequest request) {
        if (!request.changesTimes()) {
            return saved.edited(request.title(), saved.startedAt(), saved.resolvedAt());
        }
        String start = Objects.requireNonNullElse(request.startedAt(), "");
        Instant startedAt = start.isEmpty() ? saved.startedAt() : startTime(start);
        Instant resolvedAt = saved.resolvedAt();
        if (request.resolvedAt() != null) {
            resolvedAt = request.resolvedAt().isEmpty() ? null : endTime(request.resolvedAt());
        }
        requireOrder(startedAt, resolvedAt);
        return saved.edited(request.title(), startedAt, resolvedAt);
    }

    @Transactional
    public void delete(int organizationId, int id) {
        if (!get(organizationId, id).manual()) {
            throw ApiException.invalid("Only manually recorded incidents can be deleted.");
        }
        checkIncidentRepository.deleteManual(id);
        refreshStatusPages(organizationId);
    }

    /** Adds to the timeline. An entry that says so also resolves an incident recorded by hand. */
    @Transactional
    public IncidentUpdate addUpdate(int organizationId, int id, int userId, IncidentUpdateRequest request) {
        CheckIncident incident = get(organizationId, id);
        requestValidator.check(request);
        boolean resolves = request.status().equals(IncidentUpdate.RESOLVED) && incident.resolvedAt() == null;
        if (resolves && !incident.manual()) {
            throw ApiException.invalid("Auto-detected incidents resolve when the monitor recovers.");
        }
        Instant now = Instant.now();
        IncidentUpdate draft = new IncidentUpdate(0, id, request.status(), request.message(), userId, now);
        IncidentUpdate update = draft.withId(incidentUpdateRepository.create(draft));
        if (resolves) {
            checkIncidentRepository.resolveManual(id, now);
        }
        refreshStatusPages(organizationId);
        return update;
    }

    @Transactional
    public void deleteUpdate(int organizationId, int id, int updateId) {
        get(organizationId, id);
        incidentUpdateRepository.findById(updateId).filter(update -> update.incidentId() == id)
                .orElseThrow(() -> ApiException.notFound("Incident update not found"));
        incidentUpdateRepository.delete(updateId);
        refreshStatusPages(organizationId);
    }

    private static void requireOrder(Instant startedAt, @Nullable Instant resolvedAt) {
        if (resolvedAt != null && resolvedAt.isBefore(startedAt)) {
            throw ApiException.invalid("Resolved at must not be before started at.");
        }
    }

    private static Instant startTime(String text) {
        return TimeText.read(text).orElseThrow(() -> ApiException.invalid("Started at must be an RFC 3339 timestamp."));
    }

    private static Instant endTime(String text) {
        return TimeText.read(text).orElseThrow(() -> ApiException.invalid("Resolved at must be an RFC 3339 timestamp."));
    }

    /** An incident can be on any status page of the organization, so all of them are built again. */
    private void refreshStatusPages(int organizationId) {
        List<String> slugs = statusPageRepository.listByOrganization(organizationId).stream().map(StatusPage::slug).toList();
        AfterCommit.run(() -> slugs.forEach(publicStatusPages::refresh));
    }
}
