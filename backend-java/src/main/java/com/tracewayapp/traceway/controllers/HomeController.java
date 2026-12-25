package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.metrics.ServerMetricsResponse;
import com.tracewayapp.traceway.dto.telemetry.HomeOverviewResponse;
import com.tracewayapp.traceway.dto.telemetry.HomeStatsResponse;
import com.tracewayapp.traceway.security.AgentAccess;
import com.tracewayapp.traceway.security.CurrentProject;
import com.tracewayapp.traceway.security.ProjectAccess;
import com.tracewayapp.traceway.services.telemetry.HomeService;
import com.tracewayapp.traceway.web.argument.TimeParam;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** The home page of a project. */
@RestController
@RequestMapping("/api")
@ProjectAccess
class HomeController {
    private final HomeService homeService;

    HomeController(HomeService homeService) {
        this.homeService = homeService;
    }

    @GetMapping("/dashboard/overview")
    @AgentAccess
    HomeOverviewResponse overview(@CurrentProject UUID projectId) {
        return homeService.overview(projectId);
    }

    /** @param servers names separated by commas */
    @GetMapping("/dashboard")
    @AgentAccess
    ServerMetricsResponse metrics(@CurrentProject UUID projectId, @TimeParam @Nullable Instant fromDate,
            @TimeParam @Nullable Instant toDate, @RequestParam(defaultValue = "") String servers) {
        return homeService.metrics(projectId, fromDate, toDate,
                servers.isEmpty() ? List.of() : List.of(servers.split(",", -1)));
    }

    @PostMapping("/stats")
    HomeStatsResponse stats(@CurrentProject UUID projectId) {
        return homeService.stats(projectId);
    }
}
