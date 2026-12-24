package com.tracewayapp.traceway.oncall;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.tracewayapp.traceway.accounts.Models.OrganizationMember;
import com.tracewayapp.traceway.alerting.IssueArchive;
import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.binding.Binder;
import com.tracewayapp.traceway.http.binding.Required;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.middleware.Bodies;
import com.tracewayapp.traceway.oncall.OncallModels.Page;
import com.tracewayapp.traceway.projects.ProjectRepository;
import com.tracewayapp.traceway.util.GoFormat;
import com.tracewayapp.traceway.util.Pagination;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import org.jdbi.v3.core.Handle;

/** {@code page.controller.go}. Acknowledging and resolving need no write role: a paged responder must never be blocked. */
@Singleton
public final class PageController {
    private static final int MAX_BULK = 100;
    private static final Set<String> STATUSES =
            Set.of("", "active", OncallModels.OPEN, OncallModels.ACKNOWLEDGED, OncallModels.RESOLVED);

    private final PageRepository pageRepository;
    private final OncallService oncallService;
    private final PageNotificationRepository pageNotificationRepository;
    private final ProjectRepository projectRepository;
    private final IssueArchive issueArchive;
    private final Pager pager;

    @Inject
    PageController(PageRepository pageRepository, OncallService oncallService,
            PageNotificationRepository pageNotificationRepository, ProjectRepository projectRepository,
            IssueArchive issueArchive, Pager pager) {
        this.pageRepository = pageRepository;
        this.oncallService = oncallService;
        this.pageNotificationRepository = pageNotificationRepository;
        this.projectRepository = projectRepository;
        this.issueArchive = issueArchive;
        this.pager = pager;
    }

    record ListRequest(String status, @Required Pagination.Body pagination) {}

    record ResolveRequest(boolean archiveIssue) {}

    record AcknowledgeRequest(List<Long> ids) {}

    record BulkResolveRequest(List<Long> ids, boolean archiveIssues) {}

    record IssuesRequest(@Required List<String> hashes) {}

    /** A page with the exception it was opened for ({@code ""} for none) and the names of who handled it. */
    public record PageResponse(@JsonUnwrapped Page page, String issueHash, @OmitEmpty String acknowledgedByName,
                        @OmitEmpty String resolvedByName) {
        static PageResponse of(Page page, Map<Integer, OrganizationMember> members) {
            return new PageResponse(page, page.issueHash(), name(members, page.acknowledgedBy()), name(members, page.resolvedBy()));
        }

        /** Reads the names only when somebody handled one of the pages. */
        public static List<PageResponse> of(OncallService oncallService, Handle tx, int organizationId, List<Page> pages) {
            boolean handled = pages.stream().anyMatch(page -> page.acknowledgedBy() != null || page.resolvedBy() != null);
            Map<Integer, OrganizationMember> members = handled ? oncallService.members(tx, organizationId) : Map.of();
            return pages.stream().map(page -> of(page, members)).toList();
        }

        private static String name(Map<Integer, OrganizationMember> members, Integer id) {
            OrganizationMember m = id == null ? null : members.get(id);
            return m == null ? "" : m.name();
        }
    }

    void list(Ctx c) {
        ListRequest request = Bodies.bind(c, ListRequest.class, "Invalid request body");
        if (request == null) {
            return;
        }
        if (!STATUSES.contains(request.status)) {
            c.json(400, GoJson.error("Invalid status filter"));
            return;
        }
        Handle tx = Db.tx(c);
        UUID projectId = AuthContext.projectId(c);
        long page = request.pagination.page();
        int size = request.pagination.pageSize();
        int total = pageRepository.countByProject(tx, projectId, request.status);
        List<Page> pages = pageRepository.findByProject(tx, projectId, request.status, size, request.pagination.offset());
        Map<Integer, OrganizationMember> members = pages.stream()
                .filter(p -> p.acknowledgedBy() != null || p.resolvedBy() != null).findFirst()
                .map(p -> oncallService.members(tx, p.organizationId())).orElse(Map.of());
        c.json(200, new Pagination.Response<>(pages.stream().map(p -> PageResponse.of(p, members)).toList(),
                Pagination.of(page, size, total)));
    }

    void get(Ctx c) {
        Page page = load(c);
        if (page == null) {
            return;
        }
        Handle tx = Db.tx(c);
        Map<Integer, OrganizationMember> members = oncallService.members(tx, page.organizationId());
        Map<String, String> users = new TreeMap<>();
        members.forEach((id, m) -> users.put(Integer.toString(id), m.name()));
        c.json(200, GoJson.h("page", PageResponse.of(page, members),
                "notifications", pageNotificationRepository.findByPage(tx, page.id()), "users", users));
    }

    void acknowledge(Ctx c) {
        Page page = load(c);
        if (page == null) {
            return;
        }
        Handle tx = Db.tx(c);
        if (pager.acknowledge(tx, page.id(), AuthContext.userId(c), "dashboard", Instant.now())) {
            c.json(200, GoJson.h("message", "Page acknowledged"));
            return;
        }
        c.json(409, pageRepository.findById(tx, page.id())
                .map(p -> GoJson.h("error", "Page is not open", "status", p.status()))
                .orElseGet(() -> GoJson.error("Page is not open")));
    }

    void resolve(Ctx c) throws Exception {
        Page page = load(c);
        if (page == null) {
            return;
        }
        boolean archive = false;
        try {
            archive = c.bindJson(ResolveRequest.class).archiveIssue;
        } catch (Binder.BindException e) {
            // The body is optional: without one nothing is archived.
        }
        Handle tx = Db.tx(c);
        if (!pager.resolve(tx, page.id(), AuthContext.userId(c), Instant.now())) {
            c.json(409, GoJson.h("error", "Page is already resolved", "status", OncallModels.RESOLVED));
            return;
        }
        if (archive) {
            String hash = page.issueHash();
            if (hash.isEmpty()) {
                c.json(422, GoJson.error("This page is not linked to an issue"));
                return;
            }
            if (!archive(c, tx, page.projectId(), Set.of(hash), "issue")) {
                return;
            }
        }
        c.json(200, GoJson.h("message", "Page resolved", "archivedIssue", archive));
    }

    /** Archiving is a write, unlike resolving. A refusal rolls the resolve back with it. */
    private boolean archive(Ctx c, Handle tx, UUID projectId, Set<String> hashes, String noun) {
        String role = projectRepository.getEffectiveRole(tx, projectId, AuthContext.userId(c));
        if (role == null || role.isEmpty() || role.equals("readonly")) {
            c.abortWithStatusJson(403, GoJson.error("Your role in this project is read-only, so archiving the " + noun
                    + " is not permitted."));
            return false;
        }
        issueArchive.archive(projectId, hashes);
        return true;
    }

    /** Pages of another project or in another state are skipped: a bulk action races the escalator and other responders. */
    void bulkAcknowledge(Ctx c) {
        AcknowledgeRequest request = bulk(c, AcknowledgeRequest.class);
        List<Long> ids = bulkIds(c, request == null ? null : request.ids, "acknowledged");
        if (ids == null) {
            return;
        }
        Handle tx = Db.tx(c);
        Instant now = Instant.now();
        int acknowledged = 0;
        for (Page page : ofProject(c, ids)) {
            if (pager.acknowledge(tx, page.id(), AuthContext.userId(c), "dashboard", now)) {
                acknowledged++;
            }
        }
        c.json(200, GoJson.h("acknowledged", acknowledged));
    }

    /** Archives the issues of the whole selection: a page someone else resolved a moment ago was still meant. */
    void bulkResolve(Ctx c) {
        BulkResolveRequest request = bulk(c, BulkResolveRequest.class);
        List<Long> ids = bulkIds(c, request == null ? null : request.ids, "resolved");
        if (ids == null) {
            return;
        }
        Handle tx = Db.tx(c);
        Instant now = Instant.now();
        int resolved = 0;
        Set<String> hashes = new LinkedHashSet<>();
        for (Page page : ofProject(c, ids)) {
            if (pager.resolve(tx, page.id(), AuthContext.userId(c), now)) {
                resolved++;
            }
            if (request.archiveIssues && !page.issueHash().isEmpty()) {
                hashes.add(page.issueHash());
            }
        }
        if (!hashes.isEmpty() && !archive(c, tx, AuthContext.projectId(c), hashes, "issues")) {
            return;
        }
        c.json(200, GoJson.h("resolved", resolved, "archivedIssues", hashes.size()));
    }

    private static <T> T bulk(Ctx c, Class<T> type) {
        try {
            return c.bindJson(type);
        } catch (Binder.BindException e) {
            return null;
        }
    }

    private static List<Long> bulkIds(Ctx c, List<Long> ids, String done) {
        if (ids == null || ids.isEmpty()) {
            c.json(400, GoJson.error("ids array is required"));
            return null;
        }
        if (ids.size() > MAX_BULK) {
            c.json(422, GoJson.error("a maximum of " + MAX_BULK + " pages can be " + done + " at once"));
            return null;
        }
        return ids;
    }

    private List<Page> ofProject(Ctx c, List<Long> ids) {
        UUID projectId = AuthContext.projectId(c);
        return ids.stream().filter(id -> id != null && id == id.intValue()).distinct()
                .flatMap(id -> pageRepository.findById(Db.tx(c), id.intValue()).stream())
                .filter(p -> p.projectId().equals(projectId)).toList();
    }

    /** How many unresolved pages the issues opened, so the archive dialog can offer resolving them. */
    void unresolvedForIssues(Ctx c) {
        IssuesRequest request = Bodies.bind(c, IssuesRequest.class, "Invalid request body");
        if (request == null) {
            return;
        }
        if (request.hashes.size() > MAX_BULK) {
            c.json(422, GoJson.error("a maximum of " + MAX_BULK + " issues can be checked at once"));
            return;
        }
        UUID projectId = AuthContext.projectId(c);
        c.json(200, GoJson.h("count", request.hashes.stream()
                .mapToInt(h -> pageRepository.findUnresolvedByIssueHash(Db.tx(c), projectId, OncallModels.nz(h)).size()).sum()));
    }

    void openCount(Ctx c) {
        c.json(200, GoJson.h("count", pageRepository.countByProject(Db.tx(c), AuthContext.projectId(c), OncallModels.OPEN)));
    }

    private Page load(Ctx c) {
        Integer id = GoFormat.atoi(c.param("id"));
        if (id == null) {
            c.json(400, GoJson.error("Invalid page ID"));
            return null;
        }
        UUID projectId = AuthContext.projectId(c);
        Page page = pageRepository.findById(Db.tx(c), id).filter(p -> p.projectId().equals(projectId)).orElse(null);
        if (page == null) {
            c.json(404, GoJson.error("Page not found"));
        }
        return page;
    }
}
