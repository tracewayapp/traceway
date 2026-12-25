package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.dashboards.EmbedLinkRequest;
import com.tracewayapp.traceway.dto.dashboards.EmbedLinkResponse;
import com.tracewayapp.traceway.dto.dashboards.EmbeddedDashboardResponse;
import com.tracewayapp.traceway.dto.metrics.MetricQueryResponse;
import com.tracewayapp.traceway.security.AgentAccess;
import com.tracewayapp.traceway.security.Anyone;
import com.tracewayapp.traceway.security.CurrentProject;
import com.tracewayapp.traceway.security.ProjectAccess;
import com.tracewayapp.traceway.services.dashboards.EmbedService;
import com.tracewayapp.traceway.web.argument.ClientConnection;
import com.tracewayapp.traceway.web.argument.PathId;
import com.tracewayapp.traceway.web.limits.MaxBody;
import com.tracewayapp.traceway.web.limits.RateLimited;
import jakarta.servlet.http.HttpServletResponse;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Share links of dashboards. The link itself is the credential of the pages it opens. */
@RestController
@RequestMapping("/api")
class EmbedController {
    private static final String BEARER = "Bearer ";
    /** Keeps the signed view small enough to travel in a header and in the URL of a frame. */
    private static final int MAX_OPTIONS_BYTES = 2048;

    private final EmbedService embedService;

    EmbedController(EmbedService embedService) {
        this.embedService = embedService;
    }

    /** Runs before the arguments are read, so that a refusal is not kept by a cache either. */
    @ModelAttribute
    void forbidStorage(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, CacheControl.noStore().getHeaderValue());
    }

    @PostMapping("/dashboards/{id}/embed-token")
    @AgentAccess
    @ProjectAccess(write = true)
    @MaxBody(MAX_OPTIONS_BYTES)
    @ResponseStatus(HttpStatus.CREATED)
    EmbedLinkResponse createLink(@CurrentProject UUID projectId, @PathId("dashboard id") int id,
            @RequestParam(defaultValue = "") String theme, @RequestParam MultiValueMap<String, String> query,
            @RequestBody(required = false) @Nullable EmbedLinkRequest request) {
        return embedService.createLink(projectId, id, theme, query.getOrDefault("timeframe", List.of()),
                request == null ? EmbedLinkRequest.NONE : request);
    }

    @GetMapping("/embedded-dashboards/{uuid}")
    @Anyone
    @RateLimited(calls = 60)
    EmbeddedDashboardResponse open(@PathVariable String uuid,
            @RequestHeader(name = HttpHeaders.AUTHORIZATION, defaultValue = "") String authorization) {
        return embedService.dashboard(uuid, token(authorization));
    }

    /** One open page reads every widget it shows. */
    @GetMapping("/embedded-dashboards/{uuid}/widgets/{wid}")
    @Anyone
    @RateLimited(calls = 600)
    MetricQueryResponse widget(@PathVariable String uuid, @PathVariable String wid,
            @RequestHeader(name = HttpHeaders.AUTHORIZATION, defaultValue = "") String authorization, ClientConnection client) {
        return embedService.widget(uuid, token(authorization), wid, client::isGone);
    }

    /** Empty, which opens nothing, for a request without a token. */
    private static String token(String authorization) {
        return authorization.startsWith(BEARER) ? authorization.substring(BEARER.length()) : "";
    }
}
