package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.DeletedResponse;
import com.tracewayapp.traceway.dto.synthetics.StatusPageListResponse;
import com.tracewayapp.traceway.dto.synthetics.StatusPageRequest;
import com.tracewayapp.traceway.dto.synthetics.StatusPageResponse;
import com.tracewayapp.traceway.security.AgentAccess;
import com.tracewayapp.traceway.security.BearerIdentity;
import com.tracewayapp.traceway.security.CurrentOrganization;
import com.tracewayapp.traceway.security.CurrentUser;
import com.tracewayapp.traceway.security.OrganizationAccess;
import com.tracewayapp.traceway.services.synthetics.StatusPageService;
import com.tracewayapp.traceway.web.argument.PathId;
import com.tracewayapp.traceway.web.limits.MaxBody;
import java.io.IOException;
import java.io.InputStream;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** The status pages of an organization, for its administrators. */
@RestController
@RequestMapping("/api/organizations/{organizationId}/status-pages")
@OrganizationAccess(admin = true)
class StatusPageController {
    private final StatusPageService statusPageService;

    StatusPageController(StatusPageService statusPageService) {
        this.statusPageService = statusPageService;
    }

    @GetMapping
    @AgentAccess
    @OrganizationAccess
    StatusPageListResponse list(@CurrentOrganization int organizationId) {
        return StatusPageListResponse.of(statusPageService.list(organizationId));
    }

    @PostMapping
    @AgentAccess(write = true)
    @ResponseStatus(HttpStatus.CREATED)
    StatusPageResponse create(@CurrentOrganization int organizationId,
            @RequestHeader(name = HttpHeaders.HOST, defaultValue = "") String host, @RequestBody StatusPageRequest request) {
        return StatusPageResponse.of(statusPageService.create(organizationId, host, request));
    }

    @PutMapping("/{id}")
    @AgentAccess(write = true)
    StatusPageResponse update(@CurrentOrganization int organizationId, @CurrentUser BearerIdentity caller,
            @PathId(value = "status page id", min = 1) int id,
            @RequestHeader(name = HttpHeaders.HOST, defaultValue = "") String host, @RequestBody StatusPageRequest request) {
        return StatusPageResponse.of(statusPageService.update(organizationId, id, caller.isAgent(), host, request));
    }

    @DeleteMapping("/{id}")
    @AgentAccess(write = true)
    DeletedResponse delete(@CurrentOrganization int organizationId, @PathId(value = "status page id", min = 1) int id) {
        statusPageService.delete(organizationId, id);
        return DeletedResponse.DONE;
    }

    /** The body is the image itself. */
    @PostMapping("/{id}/logo")
    @MaxBody(MaxBody.OWN)
    StatusPageResponse changeLogo(@CurrentOrganization int organizationId,
            @PathId(value = "status page id", min = 1) int id, InputStream logo) throws IOException {
        return StatusPageResponse.of(statusPageService.changeLogo(organizationId, id, logo));
    }
}
