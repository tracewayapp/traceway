package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.CountResponse;
import com.tracewayapp.traceway.dto.DeletedResponse;
import com.tracewayapp.traceway.dto.PageResponse;
import com.tracewayapp.traceway.dto.synthetics.CheckDetailResponse;
import com.tracewayapp.traceway.dto.synthetics.CheckListResponse;
import com.tracewayapp.traceway.dto.synthetics.CheckOverviewRequest;
import com.tracewayapp.traceway.dto.synthetics.CheckOverviewResponse;
import com.tracewayapp.traceway.dto.synthetics.CheckRequest;
import com.tracewayapp.traceway.dto.synthetics.CheckResponse;
import com.tracewayapp.traceway.dto.synthetics.CheckResultResponse;
import com.tracewayapp.traceway.dto.synthetics.CheckResultsRequest;
import com.tracewayapp.traceway.dto.synthetics.CheckSeriesRequest;
import com.tracewayapp.traceway.dto.synthetics.CheckSeriesResponse;
import com.tracewayapp.traceway.dto.synthetics.RunQueuedResponse;
import com.tracewayapp.traceway.security.AgentAccess;
import com.tracewayapp.traceway.security.BearerIdentity;
import com.tracewayapp.traceway.security.CurrentProject;
import com.tracewayapp.traceway.security.CurrentUser;
import com.tracewayapp.traceway.security.ProjectAccess;
import com.tracewayapp.traceway.services.synthetics.CheckResultService;
import com.tracewayapp.traceway.services.synthetics.SyntheticCheckService;
import com.tracewayapp.traceway.web.argument.PathId;
import jakarta.validation.Valid;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Monitors of a project: their settings, their results and the files failed browser runs leave. */
@RestController
@RequestMapping("/api/synthetics")
@ProjectAccess
class SyntheticCheckController {
    private static final MediaType TEXT = new MediaType(MediaType.TEXT_PLAIN, StandardCharsets.UTF_8);

    private final SyntheticCheckService syntheticCheckService;
    private final CheckResultService checkResultService;

    SyntheticCheckController(SyntheticCheckService syntheticCheckService, CheckResultService checkResultService) {
        this.syntheticCheckService = syntheticCheckService;
        this.checkResultService = checkResultService;
    }

    @GetMapping("/checks")
    @AgentAccess
    CheckListResponse list(@CurrentProject UUID projectId) {
        return CheckListResponse.of(syntheticCheckService.list(projectId));
    }

    @PostMapping("/checks")
    @AgentAccess(write = true)
    @ProjectAccess(write = true)
    @ResponseStatus(HttpStatus.CREATED)
    CheckResponse create(@CurrentProject UUID projectId, @CurrentUser BearerIdentity caller, @RequestBody CheckRequest request) {
        return CheckResponse.of(syntheticCheckService.create(projectId, caller.isAgent(), request));
    }

    @GetMapping("/checks/{id}")
    @AgentAccess
    CheckDetailResponse get(@CurrentProject UUID projectId, @PathId(value = "check id", min = 1) int id) {
        CheckResponse check = CheckResponse.of(syntheticCheckService.get(projectId, id));
        return new CheckDetailResponse(check, syntheticCheckService.recentIncidents(id));
    }

    @PutMapping("/checks/{id}")
    @AgentAccess(write = true)
    @ProjectAccess(write = true)
    CheckResponse update(@CurrentProject UUID projectId, @CurrentUser BearerIdentity caller,
            @PathId(value = "check id", min = 1) int id, @RequestBody CheckRequest request) {
        return CheckResponse.of(syntheticCheckService.update(projectId, id, caller.isAgent(), request));
    }

    @DeleteMapping("/checks/{id}")
    @AgentAccess(write = true)
    @ProjectAccess(write = true)
    DeletedResponse delete(@CurrentProject UUID projectId, @PathId(value = "check id", min = 1) int id) {
        syntheticCheckService.delete(projectId, id);
        return DeletedResponse.DONE;
    }

    @PostMapping("/checks/{id}/run")
    @AgentAccess(write = true)
    @ProjectAccess(write = true)
    RunQueuedResponse runNow(@CurrentProject UUID projectId, @PathId(value = "check id", min = 1) int id) {
        syntheticCheckService.runNow(projectId, id);
        return RunQueuedResponse.DONE;
    }

    @GetMapping("/open-count")
    @AgentAccess
    CountResponse countDown(@CurrentProject UUID projectId) {
        return new CountResponse(syntheticCheckService.countDown(projectId));
    }

    @PostMapping("/overview")
    @AgentAccess
    CheckOverviewResponse overview(@CurrentProject UUID projectId, @RequestBody CheckOverviewRequest request) {
        return checkResultService.overview(projectId, request);
    }

    @PostMapping("/checks/{id}/results")
    @AgentAccess
    PageResponse<CheckResultResponse> results(@CurrentProject UUID projectId, @PathId(value = "check id", min = 1) int id,
            @Valid @RequestBody CheckResultsRequest request) {
        return checkResultService.results(projectId, id, request);
    }

    @PostMapping("/checks/{id}/series")
    @AgentAccess
    CheckSeriesResponse series(@CurrentProject UUID projectId, @PathId(value = "check id", min = 1) int id,
            @RequestBody CheckSeriesRequest request) {
        return new CheckSeriesResponse(checkResultService.series(projectId, id, request));
    }

    @GetMapping("/screenshot")
    ResponseEntity<byte[]> screenshot(@CurrentProject UUID projectId, @RequestParam(defaultValue = "") String key) {
        return ResponseEntity.ok().contentType(MediaType.IMAGE_PNG).body(checkResultService.screenshot(projectId, key));
    }

    @GetMapping("/output")
    ResponseEntity<byte[]> output(@CurrentProject UUID projectId, @RequestParam(defaultValue = "") String key) {
        return ResponseEntity.ok().contentType(TEXT).body(checkResultService.output(projectId, key));
    }
}
