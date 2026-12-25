package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.PageResponse;
import com.tracewayapp.traceway.dto.telemetry.ChartDistributionResponse;
import com.tracewayapp.traceway.dto.telemetry.ChartSeriesResponse;
import com.tracewayapp.traceway.dto.telemetry.LogChartRequest;
import com.tracewayapp.traceway.dto.telemetry.LogHistogramRequest;
import com.tracewayapp.traceway.dto.telemetry.LogHistogramResponse;
import com.tracewayapp.traceway.dto.telemetry.LogListRequest;
import com.tracewayapp.traceway.security.AgentAccess;
import com.tracewayapp.traceway.security.CurrentProject;
import com.tracewayapp.traceway.security.CurrentUser;
import com.tracewayapp.traceway.security.ProjectAccess;
import com.tracewayapp.traceway.services.telemetry.LogService;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** The logs of a project. */
@RestController
@RequestMapping("/api/logs")
@ProjectAccess
class LogController {
    private final LogService logService;

    LogController(LogService logService) {
        this.logService = logService;
    }

    /** A page of rows, or with {@code suggest} what they can be filtered by. */
    @PostMapping
    @AgentAccess
    Object list(@CurrentProject UUID projectId, @CurrentUser int userId,
            @Valid @RequestBody LogListRequest request) {
        if (request.suggest() != null) {
            return logService.suggest(projectId, userId, request.selection(), request.suggest());
        }
        return PageResponse.of(logService.list(projectId, userId, request), request.page());
    }

    @PostMapping("/histogram")
    LogHistogramResponse histogram(@CurrentProject UUID projectId, @CurrentUser int userId,
            @RequestBody LogHistogramRequest request) {
        return logService.histogram(projectId, userId, request);
    }

    @PostMapping("/attribute-series")
    ChartSeriesResponse series(@CurrentProject UUID projectId, @CurrentUser int userId, @RequestBody LogChartRequest request) {
        return ChartSeriesResponse.of(logService.series(projectId, userId, request));
    }

    @PostMapping("/attribute-distribution")
    ChartDistributionResponse distribution(@CurrentProject UUID projectId, @CurrentUser int userId,
            @RequestBody LogChartRequest request) {
        return ChartDistributionResponse.of(logService.distribution(projectId, userId, request));
    }
}
