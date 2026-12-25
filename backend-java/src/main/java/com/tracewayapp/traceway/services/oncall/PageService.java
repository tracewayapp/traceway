package com.tracewayapp.traceway.services.oncall;

import com.tracewayapp.traceway.dto.PageRequest;
import com.tracewayapp.traceway.dto.PageResponse;
import com.tracewayapp.traceway.dto.oncall.OncallPageResponse;
import com.tracewayapp.traceway.dto.oncall.PageConflictResponse;
import com.tracewayapp.traceway.dto.oncall.PageDetailResponse;
import com.tracewayapp.traceway.dto.oncall.PageDetailResponse.Delivery;
import com.tracewayapp.traceway.dto.oncall.PageListRequest;
import com.tracewayapp.traceway.dto.oncall.ResolvePagesRequest;
import com.tracewayapp.traceway.dto.oncall.ResolvedPagesResponse;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.accounts.OrganizationMember;
import com.tracewayapp.traceway.models.oncall.Page;
import com.tracewayapp.traceway.repositories.telemetry.ExceptionReads;
import com.tracewayapp.traceway.repositories.transactional.PageNotificationRepository;
import com.tracewayapp.traceway.repositories.transactional.PageRepository;
import com.tracewayapp.traceway.repositories.transactional.ProjectRepository;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** What responders do with the on-call pages of a project. */
@Service
public class PageService {
    private static final int MAX_BULK = 100;
    private static final Set<String> STATUSES = Set.of("", Page.ACTIVE, Page.OPEN, Page.ACKNOWLEDGED, Page.RESOLVED);
    private static final String READ_ONLY = "readonly";
    /** How the page was acknowledged, unlike by the link of a message. */
    private static final String VIA = "dashboard";

    private final PageRepository pageRepository;
    private final PageNotificationRepository pageNotificationRepository;
    private final ProjectRepository projectRepository;
    private final ExceptionReads exceptionReads;
    private final OncallService oncallService;
    private final Pager pager;

    PageService(PageRepository pageRepository, PageNotificationRepository pageNotificationRepository,
            ProjectRepository projectRepository, ExceptionReads exceptionReads, OncallService oncallService, Pager pager) {
        this.pageRepository = pageRepository;
        this.pageNotificationRepository = pageNotificationRepository;
        this.projectRepository = projectRepository;
        this.exceptionReads = exceptionReads;
        this.oncallService = oncallService;
        this.pager = pager;
    }

    public PageResponse<OncallPageResponse> list(UUID projectId, PageListRequest request) {
        String status = request.status();
        if (!STATUSES.contains(status)) {
            throw ApiException.badRequest("Invalid status filter");
        }
        PageRequest page = request.pagination();
        List<Page> pages = pageRepository.findByProject(projectId, status, page.pageSize(), page.offset());
        return PageResponse.of(withNames(pages), page, pageRepository.countByProject(projectId, status));
    }

    /** The pages of one organization with who handled them. The names are read only when somebody did. */
    public List<OncallPageResponse> withNames(List<Page> pages) {
        Map<Integer, OrganizationMember> members = pages.stream()
                .filter(page -> page.acknowledgedBy() != null || page.resolvedBy() != null).findFirst()
                .map(page -> oncallService.members(page.organizationId())).orElse(Map.of());
        return pages.stream().map(page -> OncallPageResponse.of(page, members)).toList();
    }

    public PageDetailResponse detail(UUID projectId, int id) {
        Page page = get(projectId, id);
        Map<Integer, OrganizationMember> members = oncallService.members(page.organizationId());
        Map<String, String> users = new TreeMap<>();
        members.forEach((userId, member) -> users.put(Integer.toString(userId), member.name()));
        List<Delivery> deliveries = pageNotificationRepository.findByPage(id).stream().map(Delivery::of).toList();
        return new PageDetailResponse(deliveries, OncallPageResponse.of(page, members), users);
    }

    public int openCount(UUID projectId) {
        return pageRepository.countByProject(projectId, Page.OPEN);
    }

    /** How many unresolved pages the issues opened, so that archiving them can offer to resolve those. */
    public int unresolvedOf(UUID projectId, List<String> issueHashes) {
        if (issueHashes.size() > MAX_BULK) {
            throw ApiException.invalid("a maximum of " + MAX_BULK + " issues can be checked at once");
        }
        return issueHashes.stream().mapToInt(hash -> pageRepository
                .findUnresolvedByIssueHash(projectId, Objects.requireNonNullElse(hash, "")).size()).sum();
    }

    /** Needs no write role: a responder who was paged must never be stopped. */
    @Transactional
    public void acknowledge(UUID projectId, int id, int userId) {
        get(projectId, id);
        if (!pager.acknowledge(id, userId, VIA, Instant.now())) {
            throw conflict("Page is not open", pageRepository.findById(id).map(Page::status).orElse(""));
        }
    }

    /** Resolving needs no write role either, but archiving the issue along with it does: without one, nothing happens. */
    @Transactional
    public void resolve(UUID projectId, int id, int userId, boolean archiveIssue) {
        Page page = get(projectId, id);
        if (!pager.resolve(id, userId, Instant.now())) {
            throw conflict("Page is already resolved", Page.RESOLVED);
        }
        if (archiveIssue) {
            if (page.issueHash().isEmpty()) {
                throw ApiException.invalid("This page is not linked to an issue");
            }
            archive(projectId, userId, Set.of(page.issueHash()), "issue");
        }
    }

    private static ApiException conflict(String message, String status) {
        return new ApiException(HttpStatus.CONFLICT.value(), message, new PageConflictResponse(message, status));
    }

    private void archive(UUID projectId, int userId, Set<String> issueHashes, String noun) {
        String role = projectRepository.getEffectiveRole(projectId, userId);
        if (role.isEmpty() || role.equals(READ_ONLY)) {
            throw ApiException.forbidden("Your role in this project is read-only, so archiving the " + noun
                    + " is not permitted.");
        }
        exceptionReads.archive(projectId, issueHashes);
    }

    /** Returns how many it was. Pages that are not open are skipped, because others act on the same ones. */
    @Transactional
    public int acknowledgeAll(UUID projectId, int userId, @Nullable List<Long> ids) {
        Instant now = Instant.now();
        return (int) ofProject(projectId, ids, "acknowledged").stream()
                .filter(page -> pager.acknowledge(page.id(), userId, VIA, now)).count();
    }

    /** Archives the issues of the whole selection: a page that somebody else resolved a moment ago was still meant. */
    @Transactional
    public ResolvedPagesResponse resolveAll(UUID projectId, int userId, ResolvePagesRequest request) {
        List<Page> pages = ofProject(projectId, request.ids(), "resolved");
        Instant now = Instant.now();
        int resolved = (int) pages.stream().filter(page -> pager.resolve(page.id(), userId, now)).count();
        Set<String> issueHashes = new LinkedHashSet<>();
        if (request.archiveIssues()) {
            pages.stream().map(Page::issueHash).filter(hash -> !hash.isEmpty()).forEach(issueHashes::add);
        }
        if (!issueHashes.isEmpty()) {
            archive(projectId, userId, issueHashes, "issues");
        }
        return new ResolvedPagesResponse(issueHashes.size(), resolved);
    }

    /** The selected pages without those of another project. */
    private List<Page> ofProject(UUID projectId, @Nullable List<Long> ids, String done) {
        if (ids == null || ids.isEmpty()) {
            throw ApiException.badRequest("ids array is required");
        }
        if (ids.size() > MAX_BULK) {
            throw ApiException.invalid("a maximum of " + MAX_BULK + " pages can be " + done + " at once");
        }
        return ids.stream().filter(id -> id != null && id == id.intValue()).distinct()
                .flatMap(id -> pageRepository.findById(id.intValue()).stream())
                .filter(page -> page.projectId().equals(projectId)).toList();
    }

    private Page get(UUID projectId, int id) {
        return pageRepository.findById(id).filter(page -> page.projectId().equals(projectId))
                .orElseThrow(() -> ApiException.notFound("Page not found"));
    }
}
