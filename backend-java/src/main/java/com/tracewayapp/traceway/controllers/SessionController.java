package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.PageResponse;
import com.tracewayapp.traceway.dto.telemetry.RecordedAtHint;
import com.tracewayapp.traceway.dto.telemetry.RecordingReasonsResponse;
import com.tracewayapp.traceway.dto.telemetry.RecordingResponse;
import com.tracewayapp.traceway.dto.telemetry.SessionDetailResponse;
import com.tracewayapp.traceway.dto.telemetry.SessionListRequest;
import com.tracewayapp.traceway.dto.telemetry.SessionResponse;
import com.tracewayapp.traceway.dto.telemetry.SessionTimelineResponse;
import com.tracewayapp.traceway.security.AgentAccess;
import com.tracewayapp.traceway.security.CurrentProject;
import com.tracewayapp.traceway.security.ProjectAccess;
import com.tracewayapp.traceway.services.telemetry.SessionService;
import com.tracewayapp.traceway.web.argument.OptionalBody;
import com.tracewayapp.traceway.web.argument.PathId;
import com.tracewayapp.traceway.web.argument.TimeParam;
import jakarta.validation.Valid;
import java.time.Instant;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** The sessions of a project, with their replays and breadcrumbs. */
@RestController
@RequestMapping("/api/sessions")
@ProjectAccess
class SessionController {
    private final SessionService sessionService;

    SessionController(SessionService sessionService) {
        this.sessionService = sessionService;
    }

    /** A page of rows, or with {@code suggest} what they can be filtered by. */
    @PostMapping
    @AgentAccess
    Object list(@CurrentProject UUID projectId, @Valid @RequestBody SessionListRequest request) {
        if (request.suggest() != null) {
            return sessionService.suggest(projectId, request, request.suggest());
        }
        return PageResponse.of(sessionService.list(projectId, request).map(SessionResponse::of), request.list().pagination());
    }

    @GetMapping("/recording-reasons")
    RecordingReasonsResponse recordingReasons(@CurrentProject UUID projectId) {
        return new RecordingReasonsResponse(sessionService.recordingReasons(projectId));
    }

    @PostMapping("/{sessionId}")
    @AgentAccess
    SessionDetailResponse get(@CurrentProject UUID projectId, @PathId("sessionId") UUID sessionId,
            @OptionalBody RecordedAtHint near) {
        return sessionService.get(projectId, sessionId, near.at());
    }

    @GetMapping("/{sessionId}/recording")
    RecordingResponse recording(@CurrentProject UUID projectId, @PathId("sessionId") UUID sessionId,
            @TimeParam @Nullable Instant startedAt) {
        return sessionService.recording(projectId, sessionId, startedAt);
    }

    @GetMapping("/{sessionId}/timeline")
    SessionTimelineResponse timeline(@CurrentProject UUID projectId, @PathId("session id") UUID sessionId,
            @TimeParam @Nullable Instant from, @TimeParam @Nullable Instant to,
            @RequestParam(required = false) @Nullable String anchor) {
        return sessionService.timeline(projectId, sessionId, from, to, anchor == null ? "start" : anchor);
    }
}
