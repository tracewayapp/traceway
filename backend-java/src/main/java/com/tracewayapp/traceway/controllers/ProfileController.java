package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.PageResponse;
import com.tracewayapp.traceway.dto.telemetry.FlameGraphResponse;
import com.tracewayapp.traceway.dto.telemetry.ListRequest;
import com.tracewayapp.traceway.dto.telemetry.ProfileBreakdownRequest;
import com.tracewayapp.traceway.dto.telemetry.ProfileDimensionsResponse;
import com.tracewayapp.traceway.dto.telemetry.ProfileFunctionResponse;
import com.tracewayapp.traceway.dto.telemetry.ProfileRangeRequest;
import com.tracewayapp.traceway.dto.telemetry.ProfileSeriesRequest;
import com.tracewayapp.traceway.dto.telemetry.ProfileStacksRequest;
import com.tracewayapp.traceway.dto.telemetry.ProfileTopFunctionsRequest;
import com.tracewayapp.traceway.dto.telemetry.ProfileTypesRequest;
import com.tracewayapp.traceway.models.telemetry.ProfileGroup;
import com.tracewayapp.traceway.models.telemetry.ProfileSeries;
import com.tracewayapp.traceway.models.telemetry.ProfileType;
import com.tracewayapp.traceway.models.telemetry.TimePoint;
import com.tracewayapp.traceway.security.AgentAccess;
import com.tracewayapp.traceway.security.CurrentProject;
import com.tracewayapp.traceway.security.ProjectAccess;
import com.tracewayapp.traceway.services.profiling.ProfileService;
import jakarta.validation.Valid;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** The profiles the services of a project sent. */
@RestController
@RequestMapping("/api/profiles")
@ProjectAccess
class ProfileController {
    private final ProfileService profileService;

    ProfileController(ProfileService profileService) {
        this.profileService = profileService;
    }

    @PostMapping("/grouped")
    @AgentAccess
    PageResponse<ProfileGroup> grouped(@CurrentProject UUID projectId, @Valid @RequestBody ListRequest request) {
        return PageResponse.of(profileService.grouped(projectId, request), request.pagination());
    }

    @PostMapping("/types")
    @AgentAccess
    List<ProfileType> types(@CurrentProject UUID projectId, @RequestBody ProfileTypesRequest request) {
        return profileService.types(projectId, request);
    }

    @PostMapping("/dimensions")
    @AgentAccess
    ProfileDimensionsResponse dimensions(@CurrentProject UUID projectId, @RequestBody ProfileRangeRequest request) {
        return ProfileDimensionsResponse.of(profileService.dimensions(projectId, request));
    }

    @PostMapping("/labels")
    @AgentAccess
    Map<String, List<String>> labels(@CurrentProject UUID projectId, @RequestBody ProfileRangeRequest request) {
        return profileService.labels(projectId, request);
    }

    @PostMapping("/series")
    @AgentAccess
    List<TimePoint> series(@CurrentProject UUID projectId, @RequestBody ProfileSeriesRequest request) {
        return profileService.series(projectId, request);
    }

    @PostMapping("/series/breakdown")
    @AgentAccess
    List<ProfileSeries> breakdown(@CurrentProject UUID projectId, @RequestBody ProfileBreakdownRequest request) {
        return profileService.breakdown(projectId, request);
    }

    @PostMapping("/flamegraph")
    @AgentAccess
    FlameGraphResponse flameGraph(@CurrentProject UUID projectId, @RequestBody ProfileStacksRequest request) {
        return profileService.flameGraph(projectId, request);
    }

    @PostMapping("/top")
    @AgentAccess
    List<ProfileFunctionResponse> topFunctions(@CurrentProject UUID projectId, @RequestBody ProfileTopFunctionsRequest request) {
        return profileService.topFunctions(projectId, request);
    }

    @PostMapping("/pprof")
    ResponseEntity<byte[]> pprof(@CurrentProject UUID projectId, @RequestBody ProfileStacksRequest request) {
        byte[] file = profileService.pprof(projectId, request);
        String name = forFileName(request.selection().serviceName()) + "-" + forFileName(request.selection().type()) + ".pprof";
        return ResponseEntity.ok().header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + name + "\"")
                .contentType(MediaType.APPLICATION_OCTET_STREAM).body(file);
    }

    private static String forFileName(String text) {
        return text.replaceAll("[^a-zA-Z0-9_-]", "_");
    }
}
