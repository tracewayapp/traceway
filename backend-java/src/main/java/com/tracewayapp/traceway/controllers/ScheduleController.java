package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.MessageResponse;
import com.tracewayapp.traceway.dto.oncall.ScheduleDetailResponse;
import com.tracewayapp.traceway.dto.oncall.ScheduleListResponse;
import com.tracewayapp.traceway.dto.oncall.ScheduleRequest;
import com.tracewayapp.traceway.dto.oncall.ScheduleResponse;
import com.tracewayapp.traceway.dto.oncall.ScheduleTimelineResponse;
import com.tracewayapp.traceway.security.AgentAccess;
import com.tracewayapp.traceway.security.CurrentOrganization;
import com.tracewayapp.traceway.security.CurrentUser;
import com.tracewayapp.traceway.security.OrganizationAccess;
import com.tracewayapp.traceway.services.oncall.ScheduleService;
import com.tracewayapp.traceway.web.argument.DeferredBody;
import com.tracewayapp.traceway.web.argument.PathId;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** The on-call schedules of an organization. */
@RestController
@RequestMapping("/api/organizations/{organizationId}/schedules")
@OrganizationAccess(admin = true)
class ScheduleController {
    private final ScheduleService scheduleService;

    ScheduleController(ScheduleService scheduleService) {
        this.scheduleService = scheduleService;
    }

    @GetMapping
    @AgentAccess
    @OrganizationAccess
    ScheduleListResponse list(@CurrentOrganization int organizationId) {
        return ScheduleListResponse.of(scheduleService.list(organizationId));
    }

    @PostMapping
    @AgentAccess(write = true)
    @ResponseStatus(HttpStatus.CREATED)
    ScheduleResponse create(@CurrentOrganization int organizationId, @CurrentUser int userId,
            @Valid @RequestBody ScheduleRequest request) {
        return ScheduleResponse.of(scheduleService.create(organizationId, userId, request));
    }

    @GetMapping("/{scheduleId}")
    @AgentAccess
    @OrganizationAccess
    ScheduleDetailResponse get(@CurrentOrganization int organizationId, @PathId("schedule ID") int scheduleId) {
        return scheduleService.detail(organizationId, scheduleId);
    }

    @PutMapping("/{scheduleId}")
    @AgentAccess(write = true)
    ScheduleResponse update(@CurrentOrganization int organizationId, @PathId("schedule ID") int scheduleId,
            DeferredBody<ScheduleRequest> body) {
        return ScheduleResponse.of(scheduleService.update(organizationId, scheduleId, body));
    }

    @DeleteMapping("/{scheduleId}")
    @AgentAccess(write = true)
    MessageResponse delete(@CurrentOrganization int organizationId, @PathId("schedule ID") int scheduleId) {
        scheduleService.delete(organizationId, scheduleId);
        return new MessageResponse("Schedule deleted");
    }

    @GetMapping("/{scheduleId}/timeline")
    @AgentAccess
    @OrganizationAccess
    ScheduleTimelineResponse timeline(@CurrentOrganization int organizationId, @PathId("schedule ID") int scheduleId,
            @RequestParam(defaultValue = "") String from, @RequestParam(defaultValue = "") String to) {
        return scheduleService.timeline(organizationId, scheduleId, from, to);
    }
}
