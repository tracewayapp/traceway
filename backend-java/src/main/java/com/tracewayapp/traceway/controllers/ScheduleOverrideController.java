package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.MessageResponse;
import com.tracewayapp.traceway.dto.oncall.OverrideRequest;
import com.tracewayapp.traceway.dto.oncall.OverrideResponse;
import com.tracewayapp.traceway.security.AgentAccess;
import com.tracewayapp.traceway.security.CurrentOrganization;
import com.tracewayapp.traceway.security.CurrentUser;
import com.tracewayapp.traceway.security.OrganizationAccess;
import com.tracewayapp.traceway.services.oncall.ScheduleOverrideService;
import com.tracewayapp.traceway.web.argument.DeferredBody;
import com.tracewayapp.traceway.web.argument.PathId;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Who stands in for whom on a schedule. */
@RestController
@RequestMapping("/api/organizations/{organizationId}/schedules/{scheduleId}/overrides")
@OrganizationAccess
class ScheduleOverrideController {
    private final ScheduleOverrideService scheduleOverrideService;

    ScheduleOverrideController(ScheduleOverrideService scheduleOverrideService) {
        this.scheduleOverrideService = scheduleOverrideService;
    }

    @PostMapping
    @AgentAccess(write = true)
    @ResponseStatus(HttpStatus.CREATED)
    OverrideResponse create(@CurrentOrganization int organizationId, @PathId("schedule ID") int scheduleId,
            @CurrentUser int userId, DeferredBody<OverrideRequest> body) {
        return OverrideResponse.of(scheduleOverrideService.create(organizationId, scheduleId, userId, body));
    }

    @DeleteMapping("/{overrideId}")
    @AgentAccess(write = true)
    MessageResponse delete(@CurrentOrganization int organizationId, @PathId("schedule ID") int scheduleId,
            @PathVariable String overrideId, @CurrentUser int userId) {
        scheduleOverrideService.delete(organizationId, scheduleId, overrideId, userId);
        return new MessageResponse("Override deleted");
    }
}
