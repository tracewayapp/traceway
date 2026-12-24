package com.tracewayapp.traceway.monitors.api;

import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.HttpException;
import com.tracewayapp.traceway.json.Nullable;
import com.tracewayapp.traceway.monitors.model.CheckIncident;
import com.tracewayapp.traceway.monitors.model.IncidentUpdate;
import com.tracewayapp.traceway.monitors.model.StatusPage;
import com.tracewayapp.traceway.monitors.store.CheckIncidentRepository;
import com.tracewayapp.traceway.monitors.store.IncidentUpdateRepository;
import com.tracewayapp.traceway.monitors.store.StatusPageRepository;
import com.tracewayapp.traceway.util.Pagination;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jdbi.v3.core.Handle;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Incidents of an organization, their public titles and timelines, and those recorded by hand on a status page. */
@Singleton
public final class IncidentController {
    private static final Duration WINDOW = Duration.ofDays(90);
    private static final int LIST_LIMIT = 200;
    private static final int MAX_TITLE = 200;
    private static final int MAX_MESSAGE = 2000;

    private final CheckIncidentRepository checkIncidentRepository;
    private final IncidentUpdateRepository incidentUpdateRepository;
    private final StatusPageRepository statusPageRepository;
    private final IncidentViews incidentViews;
    private final PublicStatusPages statusPages;

    @Inject
    public IncidentController(CheckIncidentRepository checkIncidentRepository, IncidentUpdateRepository incidentUpdateRepository,
            StatusPageRepository statusPageRepository, IncidentViews incidentViews, PublicStatusPages statusPages) {
        this.checkIncidentRepository = checkIncidentRepository;
        this.incidentUpdateRepository = incidentUpdateRepository;
        this.statusPageRepository = statusPageRepository;
        this.incidentViews = incidentViews;
        this.statusPages = statusPages;
    }

    record ManualIncidentRequest(String title, String startedAt, String resolvedAt, String message) {
        ManualIncidentRequest {
            title = title.strip();
            message = message.strip();
        }
    }

    /** An empty {@code resolvedAt} reopens the incident; an absent one leaves it alone. */
    record EditIncidentRequest(String title, @Nullable String startedAt, @Nullable String resolvedAt) {
        EditIncidentRequest {
            title = title.strip();
        }

        boolean changesTimes() {
            return startedAt != null || resolvedAt != null;
        }
    }

    record IncidentUpdateRequest(String status, String message) {
        IncidentUpdateRequest {
            message = message.strip();
        }
    }

    record PageName(int id, String name) {}

    // ---- reading ---------------------------------------------------------------------------------------------

    public void list(Ctx c) {
        int organizationId = Requests.organizationId(c);
        Handle tx = Db.tx(c);
        c.json(200, Map.of("incidents", incidentViews.ofOrganization(tx, checkIncidentRepository
                .findRecentByOrganization(tx, organizationId, Instant.now().minus(WINDOW), LIST_LIMIT))));
    }

    public void listForStatusPage(Ctx c) {
        int organizationId = Requests.organizationId(c);
        int pageId = Requests.id(c, "id", "Invalid status page id");
        Pagination.Params params = Pagination.fromQuery(c);
        Handle tx = Db.tx(c);
        StatusPage page = findPage(tx, pageId, organizationId);
        List<Integer> checkIds = PublicStatusPages.checkIds(page);
        var incidents = checkIncidentRepository
                .findByStatusPage(tx, pageId, checkIds, params.pageSize(), params.offset());
        int total = checkIncidentRepository.countByStatusPage(tx, pageId, checkIds);
        c.json(200, Map.of("statusPage", new PageName(page.id(), page.name()),
                "data", incidentViews.ofOrganization(tx, incidents),
                "pagination", Pagination.of(params.page(), params.pageSize(), total)));
    }

    public void listUpdates(Ctx c) {
        int organizationId = Requests.organizationId(c);
        Handle tx = Db.tx(c);
        CheckIncident incident = findIncident(c, tx, organizationId);
        c.json(200, Map.of("incident", incident, "updates", incidentUpdateRepository.findByIncident(tx, incident.id())));
    }

    // ---- incidents -------------------------------------------------------------------------------------------

    public void create(Ctx c) {
        int organizationId = Requests.organizationId(c);
        int pageId = Requests.id(c, "id", "Invalid status page id");
        ManualIncidentRequest request = Requests.body(c, ManualIncidentRequest.class);
        Handle tx = Db.tx(c);
        findPage(tx, pageId, organizationId);
        validateTitle(request.title(), true);
        validateMessage(request.message());
        Instant startedAt = request.startedAt().isEmpty() ? Instant.now() : startTime(request.startedAt());
        Instant resolvedAt = request.resolvedAt().isEmpty() ? null : endTime(request.resolvedAt());
        validateOrder(startedAt, resolvedAt);

        CheckIncident incident = new CheckIncident(0, null, null, pageId, request.title(), startedAt, resolvedAt, "");
        int id = checkIncidentRepository.open(tx, incident);
        incidentUpdateRepository.create(tx, new IncidentUpdate(0, id,
                resolvedAt == null ? IncidentUpdate.INVESTIGATING : IncidentUpdate.RESOLVED, request.message(), AuthContext.userId(c),
                Objects.requireNonNullElse(resolvedAt, startedAt)));
        refreshPages(c, organizationId);
        c.json(201, new CheckIncident(id, null, null, pageId, request.title(), startedAt, resolvedAt, ""));
    }

    public void update(Ctx c) {
        int organizationId = Requests.organizationId(c);
        EditIncidentRequest request = Requests.body(c, EditIncidentRequest.class);
        Handle tx = Db.tx(c);
        CheckIncident saved = findIncident(c, tx, organizationId);
        validateTitle(request.title(), saved.manual());
        if (!saved.manual() && request.changesTimes()) {
            throw HttpException.invalid("Start and resolve times of auto-detected incidents are managed by the monitor.");
        }
        checkIncidentRepository.updateTitle(tx, saved.id(), request.title());

        Instant startedAt = saved.startedAt();
        Instant resolvedAt = saved.resolvedAt();
        if (request.changesTimes()) {
            if (request.startedAt() != null && !request.startedAt().isEmpty()) {
                startedAt = startTime(request.startedAt());
            }
            if (request.resolvedAt() != null) {
                resolvedAt = request.resolvedAt().isEmpty() ? null : endTime(request.resolvedAt());
            }
            validateOrder(startedAt, resolvedAt);
            checkIncidentRepository.updateManualTimes(tx, saved.id(), startedAt, resolvedAt);
            if (saved.resolvedAt() != null && resolvedAt == null) {
                incidentUpdateRepository.create(tx, new IncidentUpdate(0, saved.id(), IncidentUpdate.INVESTIGATING, "",
                        AuthContext.userId(c), Instant.now()));
            }
        }
        refreshPages(c, organizationId);
        c.json(200, new CheckIncident(saved.id(), saved.checkId(), saved.projectId(), saved.statusPageId(), request.title(),
                startedAt, resolvedAt, saved.errorMessage()));
    }

    public void delete(Ctx c) {
        int organizationId = Requests.organizationId(c);
        Handle tx = Db.tx(c);
        CheckIncident incident = findIncident(c, tx, organizationId);
        if (!incident.manual()) {
            throw HttpException.invalid("Only manually recorded incidents can be deleted.");
        }
        checkIncidentRepository.deleteManual(tx, incident.id());
        refreshPages(c, organizationId);
        c.json(200, Map.of("deleted", true));
    }

    // ---- timeline --------------------------------------------------------------------------------------------

    public void createUpdate(Ctx c) {
        int organizationId = Requests.organizationId(c);
        IncidentUpdateRequest request = Requests.body(c, IncidentUpdateRequest.class);
        Handle tx = Db.tx(c);
        CheckIncident incident = findIncident(c, tx, organizationId);
        if (!IncidentUpdate.STATUSES.contains(request.status())) {
            throw HttpException.invalid("Status must be one of investigating, identified, monitoring, update, resolved.");
        }
        boolean resolves = request.status().equals(IncidentUpdate.RESOLVED) && incident.resolvedAt() == null;
        if (resolves && !incident.manual()) {
            throw HttpException.invalid("Auto-detected incidents resolve when the monitor recovers.");
        }
        validateMessage(request.message());

        Instant now = Instant.now();
        int userId = AuthContext.userId(c);
        int id = incidentUpdateRepository.create(tx,
                new IncidentUpdate(0, incident.id(), request.status(), request.message(), userId, now));
        if (resolves) {
            checkIncidentRepository.resolveManual(tx, incident.id(), now);
        }
        refreshPages(c, organizationId);
        c.json(201, new IncidentUpdate(id, incident.id(), request.status(), request.message(), userId, now));
    }

    public void deleteUpdate(Ctx c) {
        int organizationId = Requests.organizationId(c);
        int updateId = Requests.id(c, "updateId", "Invalid update id");
        Handle tx = Db.tx(c);
        CheckIncident incident = findIncident(c, tx, organizationId);
        incidentUpdateRepository.findById(tx, updateId).filter(update -> update.incidentId() == incident.id())
                .orElseThrow(() -> HttpException.notFound("Incident update not found"));
        incidentUpdateRepository.delete(tx, updateId);
        refreshPages(c, organizationId);
        c.json(200, Map.of("deleted", true));
    }

    // ---- shared ----------------------------------------------------------------------------------------------

    private StatusPage findPage(Handle tx, int id, int organizationId) {
        return statusPageRepository.findByIdForOrganization(tx, id, organizationId)
                .orElseThrow(() -> HttpException.notFound("Status page not found"));
    }

    private CheckIncident findIncident(Ctx c, Handle tx, int organizationId) {
        return checkIncidentRepository.findByIdInOrganization(tx, Requests.id(c, "incidentId", "Invalid incident id"),
                organizationId)
                .orElseThrow(() -> HttpException.notFound("Incident not found"));
    }

    private static void validateTitle(String title, boolean required) {
        if (required && title.isEmpty()) {
            throw HttpException.invalid("Title is required.");
        }
        if (Requests.characters(title) > MAX_TITLE) {
            throw HttpException.invalid("Title must be 200 characters or fewer.");
        }
    }

    private static void validateMessage(String message) {
        if (Requests.characters(message) > MAX_MESSAGE) {
            throw HttpException.invalid("Message must be 2000 characters or fewer.");
        }
    }

    private static void validateOrder(Instant startedAt, Instant resolvedAt) {
        if (resolvedAt != null && resolvedAt.isBefore(startedAt)) {
            throw HttpException.invalid("Resolved at must not be before started at.");
        }
    }

    private static Instant startTime(String s) {
        return Requests.time(s, HttpException.invalid("Started at must be an RFC 3339 timestamp."));
    }

    private static Instant endTime(String s) {
        return Requests.time(s, HttpException.invalid("Resolved at must be an RFC 3339 timestamp."));
    }

    /** An incident can be on any page of the organization, so all of them are rebuilt. */
    private void refreshPages(Ctx c, int organizationId) {
        List<String> slugs = statusPageRepository.listByOrganization(Db.tx(c), organizationId).stream().map(StatusPage::slug)
                .toList();
        Db.onCommit(c, () -> slugs.forEach(statusPages::refresh));
    }
}
