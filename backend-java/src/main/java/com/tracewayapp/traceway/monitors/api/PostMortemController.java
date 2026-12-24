package com.tracewayapp.traceway.monitors.api;

import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.db.Database;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.HttpException;
import com.tracewayapp.traceway.monitors.model.CheckIncident;
import com.tracewayapp.traceway.monitors.model.PostMortem;
import com.tracewayapp.traceway.monitors.store.CheckIncidentRepository;
import com.tracewayapp.traceway.monitors.store.PostMortemRepository;
import com.tracewayapp.traceway.projects.Project;
import com.tracewayapp.traceway.projects.ProjectRepository;
import com.tracewayapp.traceway.util.GoBytes;
import com.tracewayapp.traceway.util.Pagination;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jdbi.v3.core.Handle;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Post-mortems: internal documents of a project, optionally about one incident, with an edit log. */
@Singleton
public final class PostMortemController {
    private static final int MAX_TITLE = 200;
    private static final int MAX_CONTENT_BYTES = 200_000;
    private static final int MAX_TAG = 50;
    private static final int MAX_TAGS = 20;
    private static final int ACTIVITY_LIMIT = 200;

    private final ProjectRepository projectRepository;
    private final PostMortemRepository postMortemRepository;
    private final CheckIncidentRepository checkIncidentRepository;

    @Inject
    PostMortemController(ProjectRepository projectRepository, PostMortemRepository postMortemRepository,
            CheckIncidentRepository checkIncidentRepository) {
        this.projectRepository = projectRepository;
        this.postMortemRepository = postMortemRepository;
        this.checkIncidentRepository = checkIncidentRepository;
    }

    /** {@code expectedUpdatedAt} is the revision the caller read; an update refuses to overwrite a newer one. */
    record PostMortemRequest(String title, String contentMd, List<String> tags, Integer incidentId, OffsetDateTime expectedUpdatedAt) {
        PostMortemRequest {
            title = title.strip();
        }
    }

    /** The project of the request and the organization whose incidents its documents may link. */
    private record Scope(UUID projectId, int organizationId) {
        static Scope of(ProjectRepository projectRepository, Ctx c) {
            UUID projectId = AuthContext.projectId(c);
            return projectRepository.findById(Db.tx(c), projectId).map(Project::organizationId)
                    .map(organizationId -> new Scope(projectId, organizationId))
                    .orElseThrow(() -> HttpException.notFound("Project not found"));
        }
    }

    // ---- reading ---------------------------------------------------------------------------------------------

    public void list(Ctx c) {
        Scope scope = Scope.of(projectRepository, c);
        List<String> tags = c.queryArray("tag").stream().map(tag -> tag.strip().toLowerCase(Locale.ROOT)).filter(tag -> !tag.isEmpty()).toList();
        PostMortemRepository.Filter filter = new PostMortemRepository.Filter(scope.projectId(), c.query("search").strip(), tags);
        Pagination.Params params = Pagination.fromQuery(c);
        Handle tx = Db.tx(c);
        c.json(200, new Pagination.Response<>(
                postMortemRepository.list(tx, filter, params.pageSize(), params.offset()),
                Pagination.of(params.page(), params.pageSize(), postMortemRepository.count(tx, filter))));
    }

    public void get(Ctx c) {
        Scope scope = Scope.of(projectRepository, c);
        c.json(200, detail(Db.tx(c), id(c), scope));
    }

    public void activity(Ctx c) {
        Scope scope = Scope.of(projectRepository, c);
        c.json(200, Map.of("events", postMortemRepository.listEvents(Db.tx(c), id(c), scope.projectId(), ACTIVITY_LIMIT)));
    }

    // ---- writing ---------------------------------------------------------------------------------------------

    public void create(Ctx c) {
        Scope scope = Scope.of(projectRepository, c);
        PostMortemRequest request = Requests.body(c, PostMortemRequest.class);
        Handle tx = Db.tx(c);
        List<String> tags = validate(request);
        validateIncident(tx, scope, request.incidentId());
        int userId = AuthContext.userId(c);
        Instant now = now();
        PostMortem document = new PostMortem(0, scope.organizationId(), scope.projectId(), request.incidentId(), request.title(),
                request.contentMd(), tags, userId, userId, now, now);
        int[] id = {0};
        onePerIncident(() -> id[0] = postMortemRepository.create(tx, document));
        postMortemRepository.recordEvent(tx, new PostMortem.Event(0, id[0], userId, PostMortem.Event.CREATED, List.of(), now));
        c.json(201, document.withId(id[0]));
    }

    public void update(Ctx c) {
        Scope scope = Scope.of(projectRepository, c);
        int id = id(c);
        PostMortemRequest request = Requests.body(c, PostMortemRequest.class);
        Handle tx = Db.tx(c);
        postMortemRepository.lockForUpdate(tx, id, scope.projectId());
        PostMortem saved = find(tx, id, scope);
        if (request.expectedUpdatedAt() != null && !request.expectedUpdatedAt().toInstant().equals(saved.updatedAt())) {
            throw HttpException.conflict("The post-mortem was changed since it was read. Read it again and reapply the change.");
        }
        List<String> tags = validate(request);
        validateIncident(tx, scope, request.incidentId());
        List<String> changes = changes(saved, request, tags);
        if (!changes.isEmpty()) {
            int userId = AuthContext.userId(c);
            Instant now = now();
            onePerIncident(() -> postMortemRepository.update(tx, new PostMortem(id, saved.organizationId(), saved.projectId(),
                    request.incidentId(), request.title(), request.contentMd(), tags, saved.createdBy(), userId, saved.createdAt(), now)));
            postMortemRepository.recordEvent(tx, new PostMortem.Event(0, id, userId, PostMortem.Event.UPDATED, changes, now));
        }
        c.json(200, detail(tx, id, scope));
    }

    public void delete(Ctx c) {
        Scope scope = Scope.of(projectRepository, c);
        int id = id(c);
        Handle tx = Db.tx(c);
        find(tx, id, scope);
        postMortemRepository.delete(tx, id, scope.projectId());
        c.json(200, Map.of("deleted", true));
    }

    // ---- rules -----------------------------------------------------------------------------------------------

    /** Returns the tags as they are stored: lower case, without repetitions. */
    private static List<String> validate(PostMortemRequest request) {
        if (request.title().isEmpty()) {
            throw HttpException.invalid("Title is required.");
        }
        if (Requests.characters(request.title()) > MAX_TITLE) {
            throw HttpException.invalid("Title must be 200 characters or fewer.");
        }
        if (GoBytes.length(request.contentMd()) > MAX_CONTENT_BYTES) {
            throw HttpException.invalid("Content must be 200KB or smaller.");
        }
        return normalizeTags(request.tags());
    }

    static List<String> normalizeTags(List<String> given) {
        Set<String> tags = new LinkedHashSet<>();
        for (String raw : given == null ? List.<String>of() : given) {
            String tag = raw == null ? "" : raw.strip().toLowerCase(Locale.ROOT).replaceAll("[\"\\\\,]", "");
            if (tag.isEmpty() || tags.contains(tag)) {
                continue;
            }
            if (Requests.characters(tag) > MAX_TAG) {
                throw HttpException.invalid("Tags must be 50 characters or fewer.");
            }
            tags.add(tag);
        }
        if (tags.size() > MAX_TAGS) {
            throw HttpException.invalid("A post-mortem can have at most 20 tags.");
        }
        return List.copyOf(tags);
    }

    private void validateIncident(Handle tx, Scope scope, Integer incidentId) {
        if (incidentId == null) {
            return;
        }
        CheckIncident incident = checkIncidentRepository.findByIdInOrganization(tx, incidentId, scope.organizationId())
                .orElseThrow(() -> HttpException.invalid("The linked incident does not belong to this organization."));
        if (incident.projectId() != null && !incident.projectId().equals(scope.projectId())) {
            throw HttpException.invalid("The linked incident belongs to a different project.");
        }
    }

    private static List<String> changes(PostMortem saved, PostMortemRequest request, List<String> tags) {
        List<String> changes = new ArrayList<>();
        if (!saved.title().equals(request.title())) {
            changes.add("title");
        }
        if (!saved.contentMd().equals(request.contentMd())) {
            changes.add("content");
        }
        if (!Objects.requireNonNullElse(saved.tags(), List.of()).equals(tags)) {
            changes.add("tags");
        }
        if (!Objects.equals(saved.incidentId(), request.incidentId())) {
            changes.add("incident link");
        }
        return changes;
    }

    private static void onePerIncident(Runnable write) {
        try {
            write.run();
        } catch (RuntimeException e) {
            if (Database.isUniqueViolation(e)) {
                throw HttpException.invalid("This incident already has a post-mortem.");
            }
            throw e;
        }
    }

    private static int id(Ctx c) {
        return Requests.id(c, "id", "Invalid post-mortem id");
    }

    private PostMortem find(Handle tx, int id, Scope scope) {
        return postMortemRepository.findByIdForProject(tx, id, scope.projectId()).orElseThrow(PostMortemController::notFound);
    }

    private PostMortem.Detail detail(Handle tx, int id, Scope scope) {
        return postMortemRepository.findDetail(tx, id, scope.projectId()).orElseThrow(PostMortemController::notFound);
    }

    private static HttpException notFound() {
        return HttpException.notFound("Post-mortem not found");
    }

    /** As PostgreSQL stores it, so the revision a create answers with is the one a later update compares. */
    private static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS);
    }
}
