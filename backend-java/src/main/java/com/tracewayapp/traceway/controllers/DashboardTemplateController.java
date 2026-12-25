package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.dashboards.DashboardSummaryResponse;
import com.tracewayapp.traceway.dto.dashboards.DefaultDashboardsResponse;
import com.tracewayapp.traceway.dto.dashboards.TemplateInstallRequest;
import com.tracewayapp.traceway.dto.dashboards.TemplateListResponse;
import com.tracewayapp.traceway.security.AgentAccess;
import com.tracewayapp.traceway.security.CurrentProject;
import com.tracewayapp.traceway.security.CurrentUser;
import com.tracewayapp.traceway.security.ProjectAccess;
import com.tracewayapp.traceway.security.SignedIn;
import com.tracewayapp.traceway.services.dashboards.TemplateService;
import com.tracewayapp.traceway.util.Uuids;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** The template gallery, and the dashboards a project starts with. */
@RestController
@RequestMapping("/api")
class DashboardTemplateController {
    private final TemplateService templateService;

    DashboardTemplateController(TemplateService templateService) {
        this.templateService = templateService;
    }

    @GetMapping("/dashboard-templates")
    @AgentAccess
    @SignedIn
    TemplateListResponse list(@RequestParam(defaultValue = "") String search, @RequestParam(defaultValue = "") String category) {
        return new TemplateListResponse(templateService.search(search, category));
    }

    @PostMapping("/dashboard-templates/{key}/install")
    @SignedIn
    @ResponseStatus(HttpStatus.CREATED)
    DashboardSummaryResponse install(@CurrentUser int userId, @PathVariable String key,
            @RequestParam(defaultValue = "") String projectId, @RequestBody TemplateInstallRequest request) {
        return DashboardSummaryResponse.of(templateService.install(userId, Uuids.parse(projectId), key, request));
    }

    @PostMapping("/dashboards/populate-defaults")
    @ProjectAccess(write = true)
    @ResponseStatus(HttpStatus.CREATED)
    DefaultDashboardsResponse populateDefaults(@CurrentUser int userId, @CurrentProject UUID projectId) {
        return DefaultDashboardsResponse.of(templateService.populateDefaults(userId, projectId));
    }
}
