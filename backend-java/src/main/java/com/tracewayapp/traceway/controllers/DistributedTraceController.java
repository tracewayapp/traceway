package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.telemetry.DistributedTraceRequest;
import com.tracewayapp.traceway.dto.telemetry.DistributedTraceResponse;
import com.tracewayapp.traceway.security.AgentAccess;
import com.tracewayapp.traceway.security.CurrentUser;
import com.tracewayapp.traceway.security.SignedIn;
import com.tracewayapp.traceway.services.telemetry.DistributedTraceService;
import org.jspecify.annotations.Nullable;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Traces across every project the user can read, which is why no project is named. */
@RestController
@RequestMapping("/api/distributed-traces")
@SignedIn
class DistributedTraceController {
    private final DistributedTraceService distributedTraceService;

    DistributedTraceController(DistributedTraceService distributedTraceService) {
        this.distributedTraceService = distributedTraceService;
    }

    @PostMapping("/{traceId}")
    @AgentAccess
    DistributedTraceResponse get(@CurrentUser int userId, @PathVariable String traceId,
            @RequestBody(required = false) @Nullable DistributedTraceRequest request) {
        return distributedTraceService.get(userId, traceId, request == null ? null : request.recordedAt());
    }
}
