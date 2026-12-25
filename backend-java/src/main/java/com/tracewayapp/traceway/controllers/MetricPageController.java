package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.metrics.ServerMetricsResponse;
import com.tracewayapp.traceway.dto.metrics.TrafficMetricsResponse;
import com.tracewayapp.traceway.security.AgentAccess;
import com.tracewayapp.traceway.security.CurrentProject;
import com.tracewayapp.traceway.security.ProjectAccess;
import com.tracewayapp.traceway.services.metrics.MetricPages;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** The fixed sets of tiles for an application, its traffic and its servers. */
@RestController
@RequestMapping("/api/metrics")
@ProjectAccess
class MetricPageController {
    private final MetricPages metricPages;

    MetricPageController(MetricPages metricPages) {
        this.metricPages = metricPages;
    }

    @GetMapping("/application")
    @AgentAccess
    ServerMetricsResponse application(@CurrentProject UUID projectId, @RequestParam(defaultValue = "") String fromDate,
            @RequestParam(defaultValue = "") String toDate) {
        return metricPages.application(projectId, fromDate, toDate);
    }

    @GetMapping("/server")
    @AgentAccess
    ServerMetricsResponse servers(@CurrentProject UUID projectId, @RequestParam(defaultValue = "") String fromDate,
            @RequestParam(defaultValue = "") String toDate) {
        return metricPages.servers(projectId, fromDate, toDate);
    }

    @GetMapping("/stats")
    @AgentAccess
    TrafficMetricsResponse traffic(@CurrentProject UUID projectId, @RequestParam(defaultValue = "") String fromDate,
            @RequestParam(defaultValue = "") String toDate) {
        return metricPages.traffic(projectId, fromDate, toDate);
    }
}
