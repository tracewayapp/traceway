package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.dashboards.DashboardBundle;
import com.tracewayapp.traceway.dto.dashboards.DashboardDocument;
import com.tracewayapp.traceway.dto.dashboards.DashboardImportRequest;
import com.tracewayapp.traceway.dto.dashboards.DashboardImportResponse;
import com.tracewayapp.traceway.dto.dashboards.GrafanaImportRequest;
import com.tracewayapp.traceway.dto.dashboards.GrafanaImportResponse;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.security.AgentAccess;
import com.tracewayapp.traceway.security.BearerIdentity;
import com.tracewayapp.traceway.security.CurrentUser;
import com.tracewayapp.traceway.security.SignedIn;
import com.tracewayapp.traceway.services.dashboards.DashboardTransferService;
import com.tracewayapp.traceway.util.TextFormat;
import com.tracewayapp.traceway.util.Uuids;
import com.tracewayapp.traceway.web.argument.PathId;
import com.tracewayapp.traceway.web.limits.MaxBody;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Dashboards as files. */
@RestController
@RequestMapping("/api/dashboards")
@SignedIn
class DashboardTransferController {
    private final DashboardTransferService dashboardTransferService;

    DashboardTransferController(DashboardTransferService dashboardTransferService) {
        this.dashboardTransferService = dashboardTransferService;
    }

    @GetMapping("/{id}/export")
    @AgentAccess
    DashboardDocument export(@CurrentUser int userId, @PathId("dashboard id") int id) {
        return dashboardTransferService.export(userId, id);
    }

    @GetMapping("/export")
    DashboardBundle exportOrganization(@CurrentUser int userId, @RequestParam(defaultValue = "") String organizationId) {
        return dashboardTransferService.exportOrganization(userId, requiredId(organizationId));
    }

    private static int requiredId(String organizationId) {
        Integer id = TextFormat.atoi(organizationId);
        if (id == null) {
            throw ApiException.badRequest("organizationId query param is required");
        }
        return id;
    }

    @PostMapping("/import")
    @AgentAccess(write = true)
    @MaxBody(DashboardController.MAX_DOCUMENT_BYTES)
    @ResponseStatus(HttpStatus.CREATED)
    DashboardImportResponse importFile(@CurrentUser BearerIdentity user, @RequestParam(defaultValue = "") String projectId,
            @Valid @RequestBody DashboardImportRequest request) {
        return dashboardTransferService.importFile(user, Uuids.parse(projectId), request);
    }

    @PostMapping("/import/grafana")
    @MaxBody(DashboardController.MAX_DOCUMENT_BYTES)
    @ResponseStatus(HttpStatus.CREATED)
    GrafanaImportResponse importGrafana(@CurrentUser int userId, @RequestParam(defaultValue = "") String projectId,
            @Valid @RequestBody GrafanaImportRequest request) {
        return dashboardTransferService.importGrafana(userId, Uuids.parse(projectId), request);
    }
}
