package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.DeletedResponse;
import com.tracewayapp.traceway.dto.dashboards.AppliedResponse;
import com.tracewayapp.traceway.dto.dashboards.DashboardApplyRequest;
import com.tracewayapp.traceway.dto.dashboards.DashboardCopyRequest;
import com.tracewayapp.traceway.dto.dashboards.DashboardCreateRequest;
import com.tracewayapp.traceway.dto.dashboards.DashboardLibraryResponse;
import com.tracewayapp.traceway.dto.dashboards.DashboardListResponse;
import com.tracewayapp.traceway.dto.dashboards.DashboardOrderRequest;
import com.tracewayapp.traceway.dto.dashboards.DashboardResponse;
import com.tracewayapp.traceway.dto.dashboards.DashboardSummaryResponse;
import com.tracewayapp.traceway.dto.dashboards.DashboardUpdateRequest;
import com.tracewayapp.traceway.dto.dashboards.RemovedResponse;
import com.tracewayapp.traceway.dto.dashboards.ReorderedResponse;
import com.tracewayapp.traceway.security.AgentAccess;
import com.tracewayapp.traceway.security.CurrentProject;
import com.tracewayapp.traceway.security.CurrentUser;
import com.tracewayapp.traceway.security.ProjectAccess;
import com.tracewayapp.traceway.security.SignedIn;
import com.tracewayapp.traceway.services.dashboards.DashboardService;
import com.tracewayapp.traceway.util.Uuids;
import com.tracewayapp.traceway.web.argument.PathId;
import com.tracewayapp.traceway.web.limits.MaxBody;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Dashboards and the projects that show them. Most of it is about an organization, where the project in the query only says
 * which one is open: one that is missing or unknown is no error.
 */
@RestController
@RequestMapping("/api/dashboards")
@SignedIn
class DashboardController {
    /** Enough for a hundred widgets of the largest configuration. */
    static final int MAX_DOCUMENT_BYTES = 5 << 20;

    private final DashboardService dashboardService;

    DashboardController(DashboardService dashboardService) {
        this.dashboardService = dashboardService;
    }

    @GetMapping
    @AgentAccess
    @ProjectAccess
    DashboardListResponse list(@CurrentProject UUID projectId) {
        return dashboardService.list(projectId);
    }

    @GetMapping("/library")
    @AgentAccess
    DashboardLibraryResponse library(@CurrentUser int userId) {
        return dashboardService.library(userId);
    }

    @PostMapping
    @MaxBody(MAX_DOCUMENT_BYTES)
    @ResponseStatus(HttpStatus.CREATED)
    DashboardSummaryResponse create(@CurrentUser int userId, @RequestParam(defaultValue = "") String projectId,
            @RequestBody DashboardCreateRequest request) {
        return DashboardSummaryResponse.of(dashboardService.create(userId, Uuids.parse(projectId), request));
    }

    @PutMapping("/reorder")
    @ProjectAccess(write = true)
    ReorderedResponse reorder(@CurrentProject UUID projectId, @Valid @RequestBody DashboardOrderRequest request) {
        dashboardService.reorder(projectId, request.dashboardIds());
        return ReorderedResponse.DONE;
    }

    @GetMapping("/{id}")
    @AgentAccess
    DashboardResponse get(@CurrentUser int userId, @PathId("dashboard id") int id,
            @RequestParam(defaultValue = "") String projectId) {
        return dashboardService.get(userId, id, Uuids.parse(projectId));
    }

    @PutMapping("/{id}")
    @MaxBody(MAX_DOCUMENT_BYTES)
    DashboardSummaryResponse update(@CurrentUser int userId, @PathId("dashboard id") int id,
            @RequestBody DashboardUpdateRequest request) {
        return DashboardSummaryResponse.of(dashboardService.update(userId, id, request));
    }

    @DeleteMapping("/{id}")
    DeletedResponse delete(@CurrentUser int userId, @PathId("dashboard id") int id) {
        dashboardService.delete(userId, id);
        return DeletedResponse.DONE;
    }

    @PutMapping("/{id}/apply")
    AppliedResponse apply(@CurrentUser int userId, @PathId("dashboard id") int id,
            @Valid @RequestBody DashboardApplyRequest request) {
        dashboardService.apply(userId, id, request);
        return AppliedResponse.DONE;
    }

    @DeleteMapping("/{id}/apply/{projectId}")
    RemovedResponse unapply(@CurrentUser int userId, @PathId("dashboard id") int id, @PathVariable String projectId) {
        dashboardService.unapply(userId, id, Uuids.parse(projectId));
        return RemovedResponse.DONE;
    }

    @PostMapping("/{id}/copy")
    @ResponseStatus(HttpStatus.CREATED)
    DashboardSummaryResponse copy(@CurrentUser int userId, @PathId("dashboard id") int id,
            @RequestBody DashboardCopyRequest request) {
        return DashboardSummaryResponse.of(dashboardService.copy(userId, id, request));
    }
}
