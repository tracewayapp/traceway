package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.DeletedResponse;
import com.tracewayapp.traceway.dto.PageRequest;
import com.tracewayapp.traceway.dto.synthetics.IncidentCreateRequest;
import com.tracewayapp.traceway.dto.synthetics.IncidentEditRequest;
import com.tracewayapp.traceway.dto.synthetics.IncidentListResponse;
import com.tracewayapp.traceway.dto.synthetics.IncidentResponse;
import com.tracewayapp.traceway.dto.synthetics.IncidentTimelineResponse;
import com.tracewayapp.traceway.dto.synthetics.IncidentUpdateRequest;
import com.tracewayapp.traceway.dto.synthetics.IncidentUpdateResponse;
import com.tracewayapp.traceway.dto.synthetics.StatusPageIncidentsResponse;
import com.tracewayapp.traceway.security.AgentAccess;
import com.tracewayapp.traceway.security.CurrentOrganization;
import com.tracewayapp.traceway.security.CurrentUser;
import com.tracewayapp.traceway.security.OrganizationAccess;
import com.tracewayapp.traceway.services.synthetics.IncidentService;
import com.tracewayapp.traceway.web.argument.PathId;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Incidents of an organization and their public timelines. */
@RestController
@RequestMapping("/api/organizations/{organizationId}")
@OrganizationAccess
class IncidentController {
    private final IncidentService incidentService;

    IncidentController(IncidentService incidentService) {
        this.incidentService = incidentService;
    }

    @GetMapping("/incidents")
    @AgentAccess
    IncidentListResponse list(@CurrentOrganization int organizationId) {
        return new IncidentListResponse(incidentService.recent(organizationId));
    }

    @GetMapping("/status-pages/{id}/incidents")
    @AgentAccess
    StatusPageIncidentsResponse listForStatusPage(@CurrentOrganization int organizationId,
            @PathId(value = "status page id", min = 1) int id, PageRequest page) {
        return incidentService.ofStatusPage(organizationId, id, page);
    }

    @PostMapping("/status-pages/{id}/incidents")
    @OrganizationAccess(admin = true)
    @ResponseStatus(HttpStatus.CREATED)
    IncidentResponse create(@CurrentOrganization int organizationId, @CurrentUser int userId,
            @PathId(value = "status page id", min = 1) int id, @RequestBody IncidentCreateRequest request) {
        return IncidentResponse.of(incidentService.create(organizationId, id, userId, request));
    }

    @PutMapping("/incidents/{incidentId}")
    @OrganizationAccess(admin = true)
    IncidentResponse update(@CurrentOrganization int organizationId, @CurrentUser int userId,
            @PathId(value = "incident id", min = 1) int incidentId, @RequestBody IncidentEditRequest request) {
        return IncidentResponse.of(incidentService.update(organizationId, incidentId, userId, request));
    }

    @DeleteMapping("/incidents/{incidentId}")
    @OrganizationAccess(admin = true)
    DeletedResponse delete(@CurrentOrganization int organizationId, @PathId(value = "incident id", min = 1) int incidentId) {
        incidentService.delete(organizationId, incidentId);
        return DeletedResponse.DONE;
    }

    @GetMapping("/incidents/{incidentId}/updates")
    @AgentAccess
    IncidentTimelineResponse timeline(@CurrentOrganization int organizationId,
            @PathId(value = "incident id", min = 1) int incidentId) {
        return IncidentTimelineResponse.of(incidentService.get(organizationId, incidentId), incidentService.timeline(incidentId));
    }

    @PostMapping("/incidents/{incidentId}/updates")
    @OrganizationAccess(admin = true)
    @ResponseStatus(HttpStatus.CREATED)
    IncidentUpdateResponse addUpdate(@CurrentOrganization int organizationId, @CurrentUser int userId,
            @PathId(value = "incident id", min = 1) int incidentId, @RequestBody IncidentUpdateRequest request) {
        return IncidentUpdateResponse.of(incidentService.addUpdate(organizationId, incidentId, userId, request));
    }

    @DeleteMapping("/incidents/{incidentId}/updates/{updateId}")
    @OrganizationAccess(admin = true)
    DeletedResponse deleteUpdate(@CurrentOrganization int organizationId, @PathId(value = "incident id", min = 1) int incidentId,
            @PathId(value = "update id", min = 1) int updateId) {
        incidentService.deleteUpdate(organizationId, incidentId, updateId);
        return DeletedResponse.DONE;
    }
}
