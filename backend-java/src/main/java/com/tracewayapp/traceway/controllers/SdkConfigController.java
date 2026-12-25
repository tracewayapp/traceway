package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.EmptyResponse;
import com.tracewayapp.traceway.dto.sdkconfig.SdkConfigPreviewRequest;
import com.tracewayapp.traceway.dto.sdkconfig.SdkConfigPreviewResponse;
import com.tracewayapp.traceway.dto.sdkconfig.SdkConfigRuleListResponse;
import com.tracewayapp.traceway.dto.sdkconfig.SdkConfigRuleOrderRequest;
import com.tracewayapp.traceway.dto.sdkconfig.SdkConfigRuleRequest;
import com.tracewayapp.traceway.dto.sdkconfig.SdkConfigRuleResponse;
import com.tracewayapp.traceway.security.AgentAccess;
import com.tracewayapp.traceway.security.BearerIdentity;
import com.tracewayapp.traceway.security.CurrentProject;
import com.tracewayapp.traceway.security.CurrentUser;
import com.tracewayapp.traceway.security.ProjectAccess;
import com.tracewayapp.traceway.services.sdkconfig.SdkConfigService;
import com.tracewayapp.traceway.web.argument.PathId;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** The rules that tell the browser and app SDKs of a project what to record. */
@RestController
@RequestMapping("/api/sdk-config")
@ProjectAccess
class SdkConfigController {
    private final SdkConfigService sdkConfigService;

    SdkConfigController(SdkConfigService sdkConfigService) {
        this.sdkConfigService = sdkConfigService;
    }

    /** Runs before each of the handlers, and before their bodies are read. */
    @ModelAttribute
    void requireConfigurable(@CurrentProject UUID projectId) {
        sdkConfigService.requireConfigurable(projectId);
    }

    @GetMapping("/rules")
    @AgentAccess
    SdkConfigRuleListResponse list(@CurrentProject UUID projectId) {
        return SdkConfigRuleListResponse.of(sdkConfigService.rules(projectId), sdkConfigService.heartbeatSeconds());
    }

    @PostMapping("/rules")
    @AgentAccess(write = true)
    @ProjectAccess(write = true)
    @ResponseStatus(HttpStatus.CREATED)
    SdkConfigRuleResponse create(@CurrentProject UUID projectId, @CurrentUser int userId,
            @RequestBody SdkConfigRuleRequest request) {
        return SdkConfigRuleResponse.of(sdkConfigService.create(projectId, userId, request));
    }

    @PutMapping("/rules/reorder")
    @AgentAccess(write = true)
    @ProjectAccess(write = true)
    EmptyResponse reorder(@CurrentProject UUID projectId, @RequestBody SdkConfigRuleOrderRequest request) {
        sdkConfigService.reorder(projectId, Objects.requireNonNullElse(request.ids(), List.of()));
        return EmptyResponse.DONE;
    }

    @PutMapping("/rules/{id}")
    @AgentAccess(write = true)
    @ProjectAccess(write = true)
    SdkConfigRuleResponse update(@CurrentProject UUID projectId, @CurrentUser BearerIdentity caller, @PathId("rule id") int id,
            @RequestBody SdkConfigRuleRequest request) {
        return SdkConfigRuleResponse.of(sdkConfigService.update(projectId, id, caller.isAgent(), request));
    }

    @DeleteMapping("/rules/{id}")
    @AgentAccess(write = true)
    @ProjectAccess(write = true)
    EmptyResponse delete(@CurrentProject UUID projectId, @PathId("rule id") int id) {
        sdkConfigService.delete(projectId, id);
        return EmptyResponse.DONE;
    }

    @PostMapping("/preview")
    @AgentAccess
    SdkConfigPreviewResponse preview(@CurrentProject UUID projectId, @RequestBody SdkConfigPreviewRequest request) {
        return sdkConfigService.preview(projectId, request);
    }
}
