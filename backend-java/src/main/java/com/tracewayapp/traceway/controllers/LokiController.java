package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.loki.DetectedFieldsResponse;
import com.tracewayapp.traceway.dto.loki.DetectedLabelsResponse;
import com.tracewayapp.traceway.dto.loki.IndexStatsResponse;
import com.tracewayapp.traceway.dto.loki.LokiQueryData;
import com.tracewayapp.traceway.dto.loki.LokiResponse;
import com.tracewayapp.traceway.dto.loki.PatternsResponse;
import com.tracewayapp.traceway.dto.prometheus.BuildInfo;
import com.tracewayapp.traceway.query.api.QueryForm;
import com.tracewayapp.traceway.security.AgentAccess;
import com.tracewayapp.traceway.security.BasicCredentials;
import com.tracewayapp.traceway.security.CurrentProject;
import com.tracewayapp.traceway.security.ProjectAccess;
import com.tracewayapp.traceway.services.loki.LokiService;
import com.tracewayapp.traceway.web.argument.ClientConnection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The read side of Grafana Loki's HTTP API over one project's logs, so that Grafana and other LogQL clients can use Traceway as
 * a Loki data source at {@code /api/loki/<projectId>}. {@link LokiErrors} answers its errors.
 *
 * <p>Detected labels, patterns and volumes serve Grafana's Logs Drilldown, which Traceway does not support. An empty answer keeps
 * Explore working.
 */
@RestController
@RequestMapping("/api/loki/{projectId}/loki/api/v1")
@ProjectAccess
@BasicCredentials
class LokiController {
    /** The release whose API this follows. */
    private static final BuildInfo BUILD = BuildInfo.of("3.4.0", "");

    private final LokiService lokiService;

    LokiController(LokiService lokiService) {
        this.lokiService = lokiService;
    }

    @GetOrPostMapping("/query")
    @AgentAccess
    LokiResponse<LokiQueryData> query(@CurrentProject UUID projectId, QueryForm form, ClientConnection client) {
        return LokiResponse.success(lokiService.query(projectId, form, client::isGone));
    }

    @GetOrPostMapping("/query_range")
    @AgentAccess
    LokiResponse<LokiQueryData> queryRange(@CurrentProject UUID projectId, QueryForm form,
            @RequestHeader(name = "X-Loki-Response-Encoding-Flags", defaultValue = "") List<String> encodingFlags,
            ClientConnection client) {
        boolean categorize = encodingFlags.contains(LokiQueryData.CATEGORIZE);
        return LokiResponse.success(lokiService.queryRange(projectId, form, categorize, client::isGone));
    }

    @GetOrPostMapping("/labels")
    @AgentAccess
    LokiResponse<List<String>> labels(@CurrentProject UUID projectId, QueryForm form, ClientConnection client) {
        return LokiResponse.success(lokiService.labels(projectId, form, client::isGone));
    }

    /** Loki has both paths. */
    @GetMapping("/label")
    @AgentAccess
    LokiResponse<List<String>> label(@CurrentProject UUID projectId, QueryForm form, ClientConnection client) {
        return labels(projectId, form, client);
    }

    @GetMapping("/label/{name}/values")
    @AgentAccess
    LokiResponse<List<String>> labelValues(@CurrentProject UUID projectId, @PathVariable String name, QueryForm form,
            ClientConnection client) {
        return LokiResponse.success(lokiService.labelValues(projectId, name, form, client::isGone));
    }

    @GetOrPostMapping("/series")
    @AgentAccess
    LokiResponse<List<Map<String, String>>> series(@CurrentProject UUID projectId, QueryForm form, ClientConnection client) {
        return LokiResponse.success(lokiService.series(projectId, form, client::isGone));
    }

    @GetOrPostMapping("/index/stats")
    @AgentAccess
    IndexStatsResponse indexStats(@CurrentProject UUID projectId, QueryForm form, ClientConnection client) {
        return IndexStatsResponse.of(lokiService.indexStats(projectId, form, client::isGone));
    }

    @GetMapping("/detected_fields")
    @AgentAccess
    DetectedFieldsResponse detectedFields(@CurrentProject UUID projectId, QueryForm form, ClientConnection client) {
        return DetectedFieldsResponse.of(lokiService.detectedFields(projectId, form, client::isGone));
    }

    @GetMapping("/detected_labels")
    @AgentAccess
    DetectedLabelsResponse detectedLabels() {
        return DetectedLabelsResponse.NONE;
    }

    @GetMapping("/patterns")
    @AgentAccess
    PatternsResponse patterns() {
        return PatternsResponse.NONE;
    }

    @GetMapping("/index/volume")
    @AgentAccess
    LokiResponse<LokiQueryData> volume() {
        return LokiResponse.success(LokiQueryData.empty("vector"));
    }

    @GetMapping("/index/volume_range")
    @AgentAccess
    LokiResponse<LokiQueryData> volumeRange() {
        return LokiResponse.success(LokiQueryData.empty("matrix"));
    }

    @GetMapping("/status/buildinfo")
    @AgentAccess
    BuildInfo buildInfo() {
        return BUILD;
    }
}
