package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.metrics.MetricExemplarsRequest;
import com.tracewayapp.traceway.dto.metrics.MetricExemplarsResponse;
import com.tracewayapp.traceway.dto.metrics.MetricQueryRequest;
import com.tracewayapp.traceway.dto.metrics.MetricQueryResponse;
import com.tracewayapp.traceway.dto.metrics.MetricRegistryRequest;
import com.tracewayapp.traceway.dto.metrics.MetricRegistryResponse;
import com.tracewayapp.traceway.security.AgentAccess;
import com.tracewayapp.traceway.security.CurrentProject;
import com.tracewayapp.traceway.security.ProjectAccess;
import com.tracewayapp.traceway.services.metrics.MetricExemplars;
import com.tracewayapp.traceway.services.metrics.MetricQueries;
import com.tracewayapp.traceway.services.metrics.MetricRegistry;
import com.tracewayapp.traceway.web.argument.ClientConnection;
import com.tracewayapp.traceway.web.limits.MaxBody;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Metric queries of widgets, the sessions behind bad values, and what is known about a metric. */
@RestController
@RequestMapping("/api/metrics")
@ProjectAccess
class MetricQueryController {
    private static final int MAX_QUERY_BYTES = 256 << 10;

    private final MetricQueries metricQueries;
    private final MetricExemplars metricExemplars;
    private final MetricRegistry metricRegistry;

    MetricQueryController(MetricQueries metricQueries, MetricExemplars metricExemplars, MetricRegistry metricRegistry) {
        this.metricQueries = metricQueries;
        this.metricExemplars = metricExemplars;
        this.metricRegistry = metricRegistry;
    }

    @PostMapping("/query")
    @AgentAccess
    @MaxBody(MAX_QUERY_BYTES)
    MetricQueryResponse query(@CurrentProject UUID projectId, @Valid @RequestBody MetricQueryRequest request,
            ClientConnection client) {
        return metricQueries.run(projectId, request, false, client::isGone);
    }

    @PostMapping("/exemplars")
    @MaxBody(MAX_QUERY_BYTES)
    MetricExemplarsResponse exemplars(@CurrentProject UUID projectId, @Valid @RequestBody MetricExemplarsRequest request,
            ClientConnection client) {
        return new MetricExemplarsResponse(metricExemplars.worst(projectId, request, client::isGone));
    }

    @PutMapping("/registry")
    @ProjectAccess(write = true)
    MetricRegistryResponse updateRegistry(@CurrentProject UUID projectId, @Valid @RequestBody MetricRegistryRequest request) {
        return MetricRegistryResponse.of(metricRegistry.update(projectId, request));
    }
}
