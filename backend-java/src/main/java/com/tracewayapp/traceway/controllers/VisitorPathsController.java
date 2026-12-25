package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.telemetry.VisitorPathsRequest;
import com.tracewayapp.traceway.dto.telemetry.VisitorPathsResponse;
import com.tracewayapp.traceway.security.CurrentProject;
import com.tracewayapp.traceway.security.ProjectAccess;
import com.tracewayapp.traceway.services.telemetry.VisitorPathService;
import com.tracewayapp.traceway.web.argument.TimeParam;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** The routes the sessions of a browser project move through. */
@RestController
@RequestMapping("/api/visitor-paths")
@ProjectAccess
class VisitorPathsController {
    private final VisitorPathService visitorPathService;

    VisitorPathsController(VisitorPathService visitorPathService) {
        this.visitorPathService = visitorPathService;
    }

    /** @param query for the filters: as a parameter of its own, Spring would split the JSON of a single one at its commas */
    @GetMapping
    VisitorPathsResponse get(@CurrentProject UUID projectId, @TimeParam @Nullable Instant from, @TimeParam @Nullable Instant to,
            @RequestParam(defaultValue = "") String depth, @RequestParam(defaultValue = "") String event,
            @RequestParam(defaultValue = "") String suggest, @RequestParam(defaultValue = "") String key,
            @RequestParam(defaultValue = "") String search, @RequestParam MultiValueMap<String, String> query) {
        List<String> filters = query.getOrDefault("filter", List.of());
        return VisitorPathsResponse.of(visitorPathService.get(projectId,
                new VisitorPathsRequest(from, to, depth, event, filters, suggest, key, search)));
    }
}
