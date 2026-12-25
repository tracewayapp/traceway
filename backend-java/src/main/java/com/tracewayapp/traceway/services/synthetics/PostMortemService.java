package com.tracewayapp.traceway.services.synthetics;

import com.tracewayapp.traceway.dto.PageRequest;
import com.tracewayapp.traceway.dto.PageResponse;
import com.tracewayapp.traceway.dto.synthetics.PostMortemRequest;
import com.tracewayapp.traceway.dto.synthetics.PostMortemSummaryResponse;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.models.synthetics.CheckIncident;
import com.tracewayapp.traceway.models.synthetics.PostMortem;
import com.tracewayapp.traceway.repositories.transactional.CheckIncidentRepository;
import com.tracewayapp.traceway.repositories.transactional.PostMortemRepository;
import com.tracewayapp.traceway.repositories.transactional.ProjectRepository;
import com.tracewayapp.traceway.util.Strings;
import com.tracewayapp.traceway.validation.RequestValidator;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Post-mortems: internal documents of a project, optionally about one incident, with an edit log. */
@Service
public class PostMortemService {
    private static final int MAX_TAG_LENGTH = 50;
    private static final int MAX_TAGS = 20;
    private static final int ACTIVITY_LIMIT = 200;

    private final PostMortemRepository postMortemRepository;
    private final CheckIncidentRepository checkIncidentRepository;
    private final ProjectRepository projectRepository;
    private final RequestValidator requestValidator;

    PostMortemService(PostMortemRepository postMortemRepository, CheckIncidentRepository checkIncidentRepository,
            ProjectRepository projectRepository, RequestValidator requestValidator) {
        this.postMortemRepository = postMortemRepository;
        this.checkIncidentRepository = checkIncidentRepository;
        this.projectRepository = projectRepository;
        this.requestValidator = requestValidator;
    }

    /** @param tags the tags a document must all have; empty ones are ignored */
    public PageResponse<PostMortemSummaryResponse> list(UUID projectId, String search, List<String> tags, PageRequest page) {
        PostMortemRepository.Filter filter = new PostMortemRepository.Filter(projectId, Strings.trimSpace(search),
                tags.stream().map(PostMortemService::lowerCase).filter(tag -> !tag.isEmpty()).toList());
        return PageResponse.of(postMortemRepository.list(filter, page.pageSize(), page.offset()).stream()
                .map(PostMortemSummaryResponse::of).toList(), page, postMortemRepository.count(filter));
    }

    private static String lowerCase(String tag) {
        return Strings.trimSpace(tag).toLowerCase(Locale.ROOT);
    }

    public PostMortem.Detail get(UUID projectId, int id) {
        return postMortemRepository.findDetail(id, projectId).orElseThrow(PostMortemService::notFound);
    }

    private static ApiException notFound() {
        return ApiException.notFound("Post-mortem not found");
    }

    public List<PostMortem.EventItem> activity(UUID projectId, int id) {
        return postMortemRepository.listEvents(id, projectId, ACTIVITY_LIMIT);
    }

    @Transactional
    public PostMortem create(UUID projectId, int userId, PostMortemRequest request) {
        requestValidator.check(request);
        List<String> tags = normalizeTags(request.tags());
        int organizationId = organizationOf(projectId);
        requireLinkable(projectId, organizationId, request.incidentId());
        Instant now = now();
        PostMortem draft = new PostMortem(0, organizationId, projectId, request.incidentId(), request.title(),
                request.contentMd(), tags, userId, userId, now, now);
        PostMortem document = draft.withId(onePerIncident(() -> postMortemRepository.create(draft)));
        postMortemRepository.recordEvent(
                new PostMortem.Event(0, document.id(), userId, PostMortem.Event.CREATED, List.of(), now));
        return document;
    }

    private int organizationOf(UUID projectId) {
        return projectRepository.findById(projectId).map(Project::organizationId)
                .orElseThrow(() -> ApiException.notFound("Project not found"));
    }

    /** Locks the document first, so that of two edits based on the same revision only one gets through. */
    @Transactional
    public PostMortem.Detail update(UUID projectId, int id, int userId, PostMortemRequest request) {
        postMortemRepository.lockForUpdate(id, projectId);
        PostMortem saved = find(projectId, id);
        if (request.expectedUpdatedAt() != null && !request.expectedUpdatedAt().equals(saved.updatedAt())) {
            throw ApiException.conflict("The post-mortem was changed since it was read. Read it again and reapply the change.");
        }
        requestValidator.check(request);
        List<String> tags = normalizeTags(request.tags());
        requireLinkable(projectId, organizationOf(projectId), request.incidentId());
        List<String> changes = changes(saved, request, tags);
        if (!changes.isEmpty()) {
            Instant now = now();
            PostMortem edited = new PostMortem(id, saved.organizationId(), saved.projectId(), request.incidentId(),
                    request.title(), request.contentMd(), tags, saved.createdBy(), userId, saved.createdAt(), now);
            onePerIncident(() -> {
                postMortemRepository.update(edited);
                return id;
            });
            postMortemRepository.recordEvent(new PostMortem.Event(0, id, userId, PostMortem.Event.UPDATED, changes, now));
        }
        return get(projectId, id);
    }

    private PostMortem find(UUID projectId, int id) {
        return postMortemRepository.findByIdForProject(id, projectId).orElseThrow(PostMortemService::notFound);
    }

    @Transactional
    public void delete(UUID projectId, int id) {
        find(projectId, id);
        postMortemRepository.delete(id, projectId);
    }

    /** Tags as they are stored: lower case, without repetitions, and without what their storage or a filter would trip over. */
    static List<String> normalizeTags(List<@Nullable String> given) {
        Set<String> tags = new LinkedHashSet<>();
        for (String raw : given) {
            String tag = raw == null ? "" : lowerCase(raw).replaceAll("[\"\\\\,]", "");
            if (tag.codePointCount(0, tag.length()) > MAX_TAG_LENGTH) {
                throw ApiException.invalid("Tags must be 50 characters or fewer.");
            }
            if (!tag.isEmpty()) {
                tags.add(tag);
            }
        }
        if (tags.size() > MAX_TAGS) {
            throw ApiException.invalid("A post-mortem can have at most 20 tags.");
        }
        return List.copyOf(tags);
    }

    /** Incidents of the project's monitors, and those recorded on a status page, which belong to no project. */
    private void requireLinkable(UUID projectId, int organizationId, @Nullable Integer incidentId) {
        if (incidentId == null) {
            return;
        }
        CheckIncident incident = checkIncidentRepository.findByIdInOrganization(incidentId, organizationId)
                .orElseThrow(() -> ApiException.invalid("The linked incident does not belong to this organization."));
        if (incident.projectId() != null && !incident.projectId().equals(projectId)) {
            throw ApiException.invalid("The linked incident belongs to a different project.");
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

    private static int onePerIncident(Supplier<Integer> write) {
        try {
            return write.get();
        } catch (DuplicateKeyException e) {
            throw ApiException.invalid("This incident already has a post-mortem.");
        }
    }

    /** As PostgreSQL stores it, so the revision a create answers with is the one a later update compares. */
    private static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS);
    }
}
