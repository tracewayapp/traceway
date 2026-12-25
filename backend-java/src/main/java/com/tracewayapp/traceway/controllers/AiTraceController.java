package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.PageResponse;
import com.tracewayapp.traceway.dto.telemetry.AiCallsResponse;
import com.tracewayapp.traceway.dto.telemetry.AiTraceDetailResponse;
import com.tracewayapp.traceway.dto.telemetry.ListRequest;
import com.tracewayapp.traceway.dto.telemetry.RecordedAtHint;
import com.tracewayapp.traceway.dto.telemetry.RootListRequest;
import com.tracewayapp.traceway.models.telemetry.AiTraceStats;
import com.tracewayapp.traceway.security.AgentAccess;
import com.tracewayapp.traceway.security.CurrentProject;
import com.tracewayapp.traceway.security.ProjectAccess;
import com.tracewayapp.traceway.services.telemetry.AiTraceService;
import com.tracewayapp.traceway.web.argument.OptionalBody;
import com.tracewayapp.traceway.web.argument.PathId;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** The LLM calls of a project. */
@RestController
@RequestMapping("/api/ai-traces")
@ProjectAccess
class AiTraceController {
    private final AiTraceService aiTraceService;

    AiTraceController(AiTraceService aiTraceService) {
        this.aiTraceService = aiTraceService;
    }

    @PostMapping("/grouped")
    @AgentAccess
    PageResponse<AiTraceStats> grouped(@CurrentProject UUID projectId, @Valid @RequestBody RootListRequest request) {
        return PageResponse.of(aiTraceService.grouped(projectId, request), request.list().pagination());
    }

    @PostMapping("/trace")
    @AgentAccess
    AiCallsResponse calls(@CurrentProject UUID projectId, @RequestParam(defaultValue = "") String traceName,
            @Valid @RequestBody ListRequest request) {
        return aiTraceService.calls(projectId, QueryNames.required("traceName", traceName), request);
    }

    @PostMapping("/{traceId}")
    @AgentAccess
    AiTraceDetailResponse get(@CurrentProject UUID projectId, @PathId("traceId") UUID traceId,
            @OptionalBody RecordedAtHint near) {
        return aiTraceService.get(projectId, traceId, near.at());
    }
}
