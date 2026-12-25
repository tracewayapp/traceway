package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.EmptyResponse;
import com.tracewayapp.traceway.dto.sdkconfig.SdkCaptureListResponse;
import com.tracewayapp.traceway.dto.sdkconfig.SdkCaptureRequest;
import com.tracewayapp.traceway.dto.sdkconfig.SdkCaptureResponse;
import com.tracewayapp.traceway.security.CurrentProject;
import com.tracewayapp.traceway.security.CurrentUser;
import com.tracewayapp.traceway.security.ProjectAccess;
import com.tracewayapp.traceway.services.sdkconfig.SdkCaptureService;
import com.tracewayapp.traceway.services.sdkconfig.SdkConfigService;
import com.tracewayapp.traceway.web.argument.PathId;
import java.time.Instant;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Captures of one device, user or session of a project, started from the dashboard. */
@RestController
@RequestMapping("/api/sdk-config/captures")
@ProjectAccess
class SdkCaptureController {
    private final SdkCaptureService sdkCaptureService;
    private final SdkConfigService sdkConfigService;

    SdkCaptureController(SdkCaptureService sdkCaptureService, SdkConfigService sdkConfigService) {
        this.sdkCaptureService = sdkCaptureService;
        this.sdkConfigService = sdkConfigService;
    }

    /** Runs before each of the handlers, and before their bodies are read. */
    @ModelAttribute
    void requireConfigurable(@CurrentProject UUID projectId) {
        sdkConfigService.requireConfigurable(projectId);
    }

    @GetMapping
    SdkCaptureListResponse list(@CurrentProject UUID projectId) {
        return SdkCaptureListResponse.of(sdkCaptureService.list(projectId), sdkConfigService.heartbeatSeconds());
    }

    @PostMapping
    @ProjectAccess(write = true)
    @ResponseStatus(HttpStatus.CREATED)
    SdkCaptureResponse start(@CurrentProject UUID projectId, @CurrentUser int userId, @RequestBody SdkCaptureRequest request) {
        return SdkCaptureResponse.of(sdkCaptureService.start(projectId, userId, request), Instant.now());
    }

    @DeleteMapping("/{id}")
    @ProjectAccess(write = true)
    EmptyResponse cancel(@CurrentProject UUID projectId, @PathId("capture id") UUID id) {
        sdkCaptureService.cancel(projectId, id);
        return EmptyResponse.DONE;
    }
}
