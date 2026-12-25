package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.metrics.MetricInstancesResponse;
import com.tracewayapp.traceway.dto.metrics.MetricListResponse;
import com.tracewayapp.traceway.dto.metrics.MetricTagValuesResponse;
import com.tracewayapp.traceway.dto.metrics.OrganizationMetricsResponse;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.security.AgentAccess;
import com.tracewayapp.traceway.security.CurrentProject;
import com.tracewayapp.traceway.security.CurrentUser;
import com.tracewayapp.traceway.security.ProjectAccess;
import com.tracewayapp.traceway.security.SignedIn;
import com.tracewayapp.traceway.services.metrics.MetricDiscovery;
import com.tracewayapp.traceway.util.TextFormat;
import com.tracewayapp.traceway.web.argument.ClientConnection;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Which metrics, tags and instances a project or an organization has. */
@RestController
@RequestMapping("/api/metrics/discover")
@ProjectAccess
class MetricDiscoveryController {
    private final MetricDiscovery metricDiscovery;

    MetricDiscoveryController(MetricDiscovery metricDiscovery) {
        this.metricDiscovery = metricDiscovery;
    }

    @GetMapping
    @AgentAccess
    MetricListResponse metrics(@CurrentProject UUID projectId, @RequestParam(defaultValue = "") String from,
            @RequestParam(defaultValue = "") String to, ClientConnection client) {
        return new MetricListResponse(metricDiscovery.metrics(projectId, from, to, client::isGone));
    }

    @GetMapping("/instances")
    @AgentAccess
    MetricInstancesResponse instances(@CurrentProject UUID projectId, @RequestParam(defaultValue = "") String from,
            @RequestParam(defaultValue = "") String to) {
        return new MetricInstancesResponse(metricDiscovery.instances(projectId, from, to));
    }

    @GetMapping("/tags")
    @AgentAccess
    MetricTagValuesResponse tagValues(@CurrentProject UUID projectId, @RequestParam(defaultValue = "") String name,
            @RequestParam(defaultValue = "") String key, ClientConnection client) {
        return new MetricTagValuesResponse(metricDiscovery.tagValues(projectId, name, key, client::isGone));
    }

    /** For the command palette, which searches every project of the organization. */
    @GetMapping("/org")
    @AgentAccess
    @SignedIn
    OrganizationMetricsResponse organization(@CurrentUser int userId, @RequestParam(defaultValue = "") String organizationId,
            ClientConnection client) {
        Integer id = TextFormat.atoi(organizationId);
        if (id == null) {
            throw ApiException.badRequest("organizationId query param is required");
        }
        return metricDiscovery.organization(userId, id, client::isGone);
    }
}
