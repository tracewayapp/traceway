package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.PageResponse;
import com.tracewayapp.traceway.dto.overview.OrganizationServersResponse;
import com.tracewayapp.traceway.dto.overview.OverviewCountsResponse;
import com.tracewayapp.traceway.dto.overview.OverviewIncidentsRequest;
import com.tracewayapp.traceway.dto.overview.OverviewIssuesRequest;
import com.tracewayapp.traceway.dto.overview.OverviewIssuesResponse;
import com.tracewayapp.traceway.dto.overview.OverviewLogHistogramRequest;
import com.tracewayapp.traceway.dto.overview.OverviewLogHistogramResponse;
import com.tracewayapp.traceway.dto.overview.OverviewLogsRequest;
import com.tracewayapp.traceway.dto.overview.OverviewMonitorsResponse;
import com.tracewayapp.traceway.dto.overview.OverviewPagesRequest;
import com.tracewayapp.traceway.dto.overview.OverviewPagesResponse;
import com.tracewayapp.traceway.dto.overview.OverviewServiceMapRequest;
import com.tracewayapp.traceway.dto.overview.OverviewTracesRequest;
import com.tracewayapp.traceway.dto.synthetics.OrganizationIncidentResponse;
import com.tracewayapp.traceway.models.telemetry.ServiceMap;
import com.tracewayapp.traceway.models.telemetry.TraceSummary;
import com.tracewayapp.traceway.security.AgentAccess;
import com.tracewayapp.traceway.security.CurrentOrganization;
import com.tracewayapp.traceway.security.OrganizationAccess;
import com.tracewayapp.traceway.services.overview.ExploreService;
import com.tracewayapp.traceway.services.overview.IssueOverviewService;
import com.tracewayapp.traceway.services.overview.OrganizationOverviewService;
import com.tracewayapp.traceway.services.overview.ServerOverviewService;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** One view over every project of an organization, for its members. */
@RestController
@RequestMapping("/api/organizations/{organizationId}/overview")
@OrganizationAccess
class OrganizationOverviewController {
    private final ServerOverviewService serverOverviewService;
    private final IssueOverviewService issueOverviewService;
    private final OrganizationOverviewService organizationOverviewService;
    private final ExploreService exploreService;

    OrganizationOverviewController(ServerOverviewService serverOverviewService, IssueOverviewService issueOverviewService,
            OrganizationOverviewService organizationOverviewService, ExploreService exploreService) {
        this.serverOverviewService = serverOverviewService;
        this.issueOverviewService = issueOverviewService;
        this.organizationOverviewService = organizationOverviewService;
        this.exploreService = exploreService;
    }

    @GetMapping("/servers")
    @AgentAccess
    OrganizationServersResponse servers(@CurrentOrganization int organizationId) {
        return serverOverviewService.servers(organizationId);
    }

    @PostMapping("/issues")
    @AgentAccess
    OverviewIssuesResponse issues(@CurrentOrganization int organizationId, @Valid @RequestBody OverviewIssuesRequest request) {
        return issueOverviewService.issues(organizationId, request);
    }

    @PostMapping("/pages")
    @AgentAccess
    OverviewPagesResponse pages(@CurrentOrganization int organizationId, @Valid @RequestBody OverviewPagesRequest request) {
        return organizationOverviewService.pages(organizationId, request);
    }

    @GetMapping("/counts")
    @AgentAccess
    OverviewCountsResponse counts(@CurrentOrganization int organizationId) {
        return organizationOverviewService.counts(organizationId);
    }

    @PostMapping("/incidents")
    @AgentAccess
    PageResponse<OrganizationIncidentResponse> incidents(@CurrentOrganization int organizationId,
            @Valid @RequestBody OverviewIncidentsRequest request) {
        return organizationOverviewService.incidents(organizationId, request);
    }

    @GetMapping("/monitors")
    @AgentAccess
    OverviewMonitorsResponse monitors(@CurrentOrganization int organizationId) {
        return organizationOverviewService.monitors(organizationId);
    }

    /** A page of logs, or with {@code suggest} what they can be filtered by. */
    @PostMapping("/logs")
    Object logs(@CurrentOrganization int organizationId, @Valid @RequestBody OverviewLogsRequest request) {
        return request.suggest() == null ? exploreService.logs(organizationId, request)
                : exploreService.suggest(organizationId, request, request.suggest());
    }

    @PostMapping("/logs/histogram")
    OverviewLogHistogramResponse logHistogram(@CurrentOrganization int organizationId,
            @RequestBody OverviewLogHistogramRequest request) {
        return exploreService.histogram(organizationId, request);
    }

    @PostMapping("/traces")
    PageResponse<TraceSummary> traces(@CurrentOrganization int organizationId, @Valid @RequestBody OverviewTracesRequest request) {
        return exploreService.traces(organizationId, request);
    }

    @PostMapping("/service-map")
    ServiceMap serviceMap(@CurrentOrganization int organizationId, @RequestBody OverviewServiceMapRequest request) {
        return exploreService.serviceMap(organizationId, request);
    }
}
