package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.PageResponse;
import com.tracewayapp.traceway.dto.telemetry.EndpointChartRequest;
import com.tracewayapp.traceway.dto.telemetry.EndpointChartResponse;
import com.tracewayapp.traceway.dto.telemetry.EndpointDetailResponse;
import com.tracewayapp.traceway.dto.telemetry.EndpointListRequest;
import com.tracewayapp.traceway.dto.telemetry.EndpointRequestsRequest;
import com.tracewayapp.traceway.dto.telemetry.EndpointResponse;
import com.tracewayapp.traceway.dto.telemetry.ListRequest;
import com.tracewayapp.traceway.dto.telemetry.RecordedAtHint;
import com.tracewayapp.traceway.dto.telemetry.SlowThresholdRequest;
import com.tracewayapp.traceway.dto.telemetry.SlowThresholdResponse;
import com.tracewayapp.traceway.dto.telemetry.SlowThresholdSavedResponse;
import com.tracewayapp.traceway.models.telemetry.EndpointStats;
import com.tracewayapp.traceway.models.telemetry.SlowThreshold;
import com.tracewayapp.traceway.security.AgentAccess;
import com.tracewayapp.traceway.security.CurrentProject;
import com.tracewayapp.traceway.security.ProjectAccess;
import com.tracewayapp.traceway.services.telemetry.EndpointService;
import com.tracewayapp.traceway.web.argument.OptionalBody;
import com.tracewayapp.traceway.web.argument.PathId;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** The endpoints of a project and the requests they answered. */
@RestController
@RequestMapping("/api/endpoints")
@ProjectAccess
class EndpointController {
    private final EndpointService endpointService;

    EndpointController(EndpointService endpointService) {
        this.endpointService = endpointService;
    }

    @PostMapping
    @AgentAccess
    PageResponse<EndpointResponse> list(@CurrentProject UUID projectId, @Valid @RequestBody ListRequest request) {
        return PageResponse.of(endpointService.list(projectId, request).map(EndpointResponse::of), request.pagination());
    }

    @PostMapping("/grouped")
    @AgentAccess
    PageResponse<EndpointStats> grouped(@CurrentProject UUID projectId, @Valid @RequestBody EndpointListRequest request) {
        return PageResponse.of(endpointService.grouped(projectId, request), request.list().pagination());
    }

    @PostMapping("/chart")
    @AgentAccess
    EndpointChartResponse chart(@CurrentProject UUID projectId, @Valid @RequestBody EndpointChartRequest request) {
        return EndpointChartResponse.of(endpointService.chart(projectId, request));
    }

    /** A page of rows, or with {@code suggest} what they can be filtered by. */
    @PostMapping("/endpoint")
    @AgentAccess
    Object requests(@CurrentProject UUID projectId, @RequestParam(defaultValue = "") String endpoint,
            @Valid @RequestBody EndpointRequestsRequest request) {
        String name = QueryNames.required("endpoint", endpoint);
        return request.suggest() == null ? endpointService.requests(projectId, name, request)
                : endpointService.suggest(projectId, name, request, request.suggest());
    }

    @GetMapping("/slow")
    @AgentAccess
    SlowThresholdResponse slowThreshold(@CurrentProject UUID projectId, @RequestParam(defaultValue = "") String endpoint) {
        return SlowThresholdResponse.of(endpointService.slowThreshold(projectId, QueryNames.required("endpoint", endpoint)));
    }

    @PostMapping("/slow")
    @AgentAccess(write = true)
    @ProjectAccess(write = true)
    SlowThresholdSavedResponse setSlowThreshold(@CurrentProject UUID projectId,
            @Valid @RequestBody SlowThresholdRequest request) {
        endpointService.setSlowThreshold(projectId, request.endpoint(), new SlowThreshold(request.offsetMs(), request.reason()));
        return new SlowThresholdSavedResponse(request.offsetMs());
    }

    @PostMapping("/{endpointId}")
    @AgentAccess
    EndpointDetailResponse get(@CurrentProject UUID projectId, @PathId("endpointId") UUID endpointId,
            @OptionalBody RecordedAtHint near) {
        return endpointService.get(projectId, endpointId, near.at());
    }
}
