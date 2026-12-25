package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.CountResponse;
import com.tracewayapp.traceway.dto.MessageResponse;
import com.tracewayapp.traceway.dto.PageResponse;
import com.tracewayapp.traceway.dto.oncall.AcknowledgePagesRequest;
import com.tracewayapp.traceway.dto.oncall.AcknowledgedPagesResponse;
import com.tracewayapp.traceway.dto.oncall.IssuePagesRequest;
import com.tracewayapp.traceway.dto.oncall.OncallPageResponse;
import com.tracewayapp.traceway.dto.oncall.PageDetailResponse;
import com.tracewayapp.traceway.dto.oncall.PageListRequest;
import com.tracewayapp.traceway.dto.oncall.ResolvePageRequest;
import com.tracewayapp.traceway.dto.oncall.ResolvePagesRequest;
import com.tracewayapp.traceway.dto.oncall.ResolvedPageResponse;
import com.tracewayapp.traceway.dto.oncall.ResolvedPagesResponse;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.security.AgentAccess;
import com.tracewayapp.traceway.security.CurrentProject;
import com.tracewayapp.traceway.security.CurrentUser;
import com.tracewayapp.traceway.security.ProjectAccess;
import com.tracewayapp.traceway.services.oncall.PageService;
import com.tracewayapp.traceway.web.argument.DeferredBody;
import com.tracewayapp.traceway.web.argument.PathId;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** The on-call pages of a project. Nothing here needs a write role: a responder who was paged must never be stopped. */
@RestController
@RequestMapping("/api/pages")
@ProjectAccess
class PageController {
    private final PageService pageService;

    PageController(PageService pageService) {
        this.pageService = pageService;
    }

    @PostMapping
    @AgentAccess
    PageResponse<OncallPageResponse> list(@CurrentProject UUID projectId, @Valid @RequestBody PageListRequest request) {
        return pageService.list(projectId, request);
    }

    @GetMapping("/open-count")
    @AgentAccess
    CountResponse openCount(@CurrentProject UUID projectId) {
        return new CountResponse(pageService.openCount(projectId));
    }

    @PostMapping("/for-issues")
    @AgentAccess
    CountResponse unresolvedOfIssues(@CurrentProject UUID projectId, @Valid @RequestBody IssuePagesRequest request) {
        return new CountResponse(pageService.unresolvedOf(projectId, request.hashes()));
    }

    @PostMapping("/bulk-acknowledge")
    AcknowledgedPagesResponse acknowledgeAll(@CurrentProject UUID projectId, @CurrentUser int userId,
            @RequestBody AcknowledgePagesRequest request) {
        return new AcknowledgedPagesResponse(pageService.acknowledgeAll(projectId, userId, request.ids()));
    }

    @PostMapping("/bulk-resolve")
    ResolvedPagesResponse resolveAll(@CurrentProject UUID projectId, @CurrentUser int userId,
            @RequestBody ResolvePagesRequest request) {
        return pageService.resolveAll(projectId, userId, request);
    }

    @GetMapping("/{id}")
    @AgentAccess
    PageDetailResponse get(@CurrentProject UUID projectId, @PathId("page ID") int id) {
        return pageService.detail(projectId, id);
    }

    @PostMapping("/{id}/acknowledge")
    @AgentAccess(write = true)
    MessageResponse acknowledge(@CurrentProject UUID projectId, @PathId("page ID") int id, @CurrentUser int userId) {
        pageService.acknowledge(projectId, id, userId);
        return new MessageResponse("Page acknowledged");
    }

    @PostMapping("/{id}/resolve")
    @AgentAccess(write = true)
    ResolvedPageResponse resolve(@CurrentProject UUID projectId, @PathId("page ID") int id, @CurrentUser int userId,
            DeferredBody<ResolvePageRequest> body) {
        boolean archiveIssue = wantsArchive(body);
        pageService.resolve(projectId, id, userId, archiveIssue);
        return new ResolvedPageResponse(archiveIssue, "Page resolved");
    }

    /** The body is optional, and one that cannot be read must not keep the page open. */
    private static boolean wantsArchive(DeferredBody<ResolvePageRequest> body) {
        try {
            return body.get().archiveIssue();
        } catch (ApiException e) {
            return false;
        }
    }
}
