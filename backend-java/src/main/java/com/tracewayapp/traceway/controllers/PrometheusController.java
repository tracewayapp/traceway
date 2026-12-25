package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.prometheus.BuildInfo;
import com.tracewayapp.traceway.dto.prometheus.MetricMetadata;
import com.tracewayapp.traceway.dto.prometheus.PrometheusQueryData;
import com.tracewayapp.traceway.dto.prometheus.PrometheusResponse;
import com.tracewayapp.traceway.query.api.QueryForm;
import com.tracewayapp.traceway.security.AgentAccess;
import com.tracewayapp.traceway.security.BasicCredentials;
import com.tracewayapp.traceway.security.CurrentProject;
import com.tracewayapp.traceway.security.ProjectAccess;
import com.tracewayapp.traceway.services.prometheus.PrometheusService;
import com.tracewayapp.traceway.web.argument.ClientConnection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The read side of the Prometheus HTTP API over one project's metrics, so that Grafana and other PromQL clients can use
 * Traceway as a Prometheus data source at {@code /api/prometheus/<projectId>}. {@link PrometheusErrors} answers its errors.
 */
@RestController
@RequestMapping("/api/prometheus/{projectId}/api/v1")
@ProjectAccess
@BasicCredentials
class PrometheusController {
    /** The release whose engine evaluates the queries. */
    private static final BuildInfo BUILD = BuildInfo.of("3.16.0", "java" + Runtime.version());

    private final PrometheusService prometheusService;

    PrometheusController(PrometheusService prometheusService) {
        this.prometheusService = prometheusService;
    }

    @GetOrPostMapping("/query")
    @AgentAccess
    PrometheusResponse<PrometheusQueryData> query(@CurrentProject UUID projectId, QueryForm form, ClientConnection client) {
        return prometheusService.query(projectId, form, client::isGone);
    }

    @GetOrPostMapping("/query_range")
    @AgentAccess
    PrometheusResponse<PrometheusQueryData> queryRange(@CurrentProject UUID projectId, QueryForm form, ClientConnection client) {
        return prometheusService.queryRange(projectId, form, client::isGone);
    }

    @GetOrPostMapping("/series")
    @AgentAccess
    PrometheusResponse<List<Map<String, String>>> series(@CurrentProject UUID projectId, QueryForm form,
            ClientConnection client) {
        return prometheusService.series(projectId, form, client::isGone);
    }

    @GetOrPostMapping("/labels")
    @AgentAccess
    PrometheusResponse<List<String>> labels(@CurrentProject UUID projectId, QueryForm form, ClientConnection client) {
        return prometheusService.labels(projectId, form, client::isGone);
    }

    @GetMapping("/label/{name}/values")
    @AgentAccess
    PrometheusResponse<List<String>> labelValues(@CurrentProject UUID projectId, @PathVariable String name, QueryForm form,
            ClientConnection client) {
        return prometheusService.labelValues(projectId, name, form, client::isGone);
    }

    @GetMapping("/metadata")
    @AgentAccess
    PrometheusResponse<Map<String, List<MetricMetadata>>> metadata(@CurrentProject UUID projectId, QueryForm form) {
        return PrometheusResponse.success(prometheusService.metadata(projectId, form));
    }

    /** Exemplars of client metrics point at sessions, which a Prometheus client cannot open, so there are none. */
    @GetOrPostMapping("/query_exemplars")
    @AgentAccess
    PrometheusResponse<List<String>> queryExemplars() {
        return PrometheusResponse.success(List.of());
    }

    @GetOrPostMapping("/format_query")
    @AgentAccess
    PrometheusResponse<String> formatQuery(QueryForm form) {
        return PrometheusResponse.success(prometheusService.format(form));
    }

    @GetMapping("/status/buildinfo")
    @AgentAccess
    PrometheusResponse<BuildInfo> buildInfo() {
        return PrometheusResponse.success(BUILD);
    }
}
