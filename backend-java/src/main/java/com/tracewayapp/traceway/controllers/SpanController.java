package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.telemetry.ChartDistributionResponse;
import com.tracewayapp.traceway.dto.telemetry.ChartSeriesResponse;
import com.tracewayapp.traceway.dto.telemetry.SpanAttributesResponse;
import com.tracewayapp.traceway.dto.telemetry.SpanChartRequest;
import com.tracewayapp.traceway.dto.telemetry.SpanSearchRequest;
import com.tracewayapp.traceway.dto.telemetry.TraceResponse;
import com.tracewayapp.traceway.models.telemetry.ServiceMap;
import com.tracewayapp.traceway.security.AgentAccess;
import com.tracewayapp.traceway.security.CurrentProject;
import com.tracewayapp.traceway.security.CurrentUser;
import com.tracewayapp.traceway.security.ProjectAccess;
import com.tracewayapp.traceway.services.telemetry.SpanService;
import com.tracewayapp.traceway.services.telemetry.TraceService;
import com.tracewayapp.traceway.web.argument.TimeParam;
import jakarta.validation.Valid;
import java.time.Instant;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** The spans of a project and the traces they belong to. */
@RestController
@RequestMapping("/api")
@ProjectAccess
class SpanController {
    private static final MediaType PROTOBUF = MediaType.parseMediaType("application/x-protobuf");

    private final SpanService spanService;
    private final TraceService traceService;

    SpanController(SpanService spanService, TraceService traceService) {
        this.spanService = spanService;
        this.traceService = traceService;
    }

    /** A page of rows, or with {@code suggest} what they can be filtered by. */
    @PostMapping("/spans/search")
    @AgentAccess
    Object search(@CurrentProject UUID projectId, @Valid @RequestBody SpanSearchRequest request) {
        return request.suggest() == null ? spanService.search(projectId, request)
                : spanService.suggest(projectId, request.selection(), request.suggest());
    }

    @PostMapping("/spans/series")
    ChartSeriesResponse series(@CurrentProject UUID projectId, @RequestBody SpanChartRequest request) {
        return ChartSeriesResponse.of(spanService.series(projectId, request));
    }

    @PostMapping("/spans/distribution")
    ChartDistributionResponse distribution(@CurrentProject UUID projectId, @RequestBody SpanChartRequest request) {
        return ChartDistributionResponse.of(spanService.distribution(projectId, request));
    }

    @GetMapping("/spans/traces/{traceId}")
    @AgentAccess
    TraceResponse trace(@CurrentProject UUID projectId, @CurrentUser int userId, @PathVariable String traceId,
            @TimeParam @Nullable Instant at) {
        return traceService.get(userId, projectId, traceId, at);
    }

    @GetMapping("/spans/traces/{traceId}/service-map")
    ServiceMap serviceMap(@CurrentProject UUID projectId, @CurrentUser int userId, @PathVariable String traceId,
            @TimeParam @Nullable Instant at) {
        return traceService.serviceMap(userId, projectId, traceId, at);
    }

    @GetMapping("/spans/traces/{traceId}/spans/{spanId}/attributes")
    @AgentAccess
    SpanAttributesResponse attributes(@CurrentProject UUID projectId, @PathVariable String traceId, @PathVariable String spanId,
            @TimeParam @Nullable Instant at) {
        return traceService.attributes(projectId, traceId, spanId, at);
    }

    @GetMapping("/otel/spans/{traceId}/{spanId}")
    @AgentAccess
    ResponseEntity<byte[]> otlp(@CurrentProject UUID projectId, @PathVariable String traceId, @PathVariable String spanId,
            @TimeParam @Nullable Instant at) {
        return ResponseEntity.ok().contentType(PROTOBUF).body(traceService.otlp(projectId, traceId, spanId, at));
    }
}
