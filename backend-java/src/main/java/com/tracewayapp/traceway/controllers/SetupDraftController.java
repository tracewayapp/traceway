package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.StatusResponse;
import com.tracewayapp.traceway.dto.projects.BatchProjectResponse;
import com.tracewayapp.traceway.dto.projects.BatchProjectsResponse;
import com.tracewayapp.traceway.dto.setup.RejectDraftRequest;
import com.tracewayapp.traceway.dto.setup.SetupDraftResponse;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.security.CurrentUser;
import com.tracewayapp.traceway.security.SignedIn;
import com.tracewayapp.traceway.services.setup.SetupService;
import com.tracewayapp.traceway.util.TextFormat;
import com.tracewayapp.traceway.web.argument.InstanceAddress;
import com.tracewayapp.traceway.web.argument.OptionalBody;
import com.tracewayapp.traceway.web.limits.RateLimited;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Where a member decides about the plan of a setup agent. */
@RestController
@RequestMapping("/api/setup/drafts")
@SignedIn
class SetupDraftController {
    private final SetupService setupService;

    SetupDraftController(SetupService setupService) {
        this.setupService = setupService;
    }

    @GetMapping
    @RateLimited(calls = 60, by = RateLimited.Client.USER)
    SetupDraftResponse find(@CurrentUser int userId, @RequestParam(defaultValue = "") String organizationId,
            @InstanceAddress String backendUrl) {
        Integer organization = TextFormat.atoi(organizationId);
        if (organization == null) {
            throw ApiException.badRequest("organizationId is required");
        }
        return new SetupDraftResponse(setupService.draft(organization, userId, backendUrl).orElse(null));
    }

    @PostMapping("/{id}/approve")
    BatchProjectsResponse approve(@CurrentUser int userId, @PathVariable String id, @InstanceAddress String backendUrl) {
        return new BatchProjectsResponse(setupService.approve(id, userId).stream()
                .map(result -> BatchProjectResponse.of(result.project(), result.status(), backendUrl)).toList());
    }

    @PostMapping("/{id}/reject")
    StatusResponse reject(@CurrentUser int userId, @PathVariable String id, @OptionalBody RejectDraftRequest request) {
        setupService.reject(id, userId, request.reason());
        return new StatusResponse("rejected");
    }
}
