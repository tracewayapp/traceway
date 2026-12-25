package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.StatusResponse;
import com.tracewayapp.traceway.dto.setup.SetupPlan;
import com.tracewayapp.traceway.dto.setup.SetupPlanStatusResponse;
import com.tracewayapp.traceway.dto.setup.SetupSessionResponse;
import com.tracewayapp.traceway.security.CurrentOrganization;
import com.tracewayapp.traceway.security.CurrentUser;
import com.tracewayapp.traceway.security.SetupToken;
import com.tracewayapp.traceway.services.setup.SetupService;
import com.tracewayapp.traceway.web.argument.InstanceAddress;
import com.tracewayapp.traceway.web.limits.RateLimited;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** What a setup agent calls. Its plan is decided in the dashboard, through {@link SetupDraftController}. */
@RestController
@RequestMapping("/api/setup")
@SetupToken
class SetupController {
    private final SetupService setupService;

    SetupController(SetupService setupService) {
        this.setupService = setupService;
    }

    @GetMapping("/session")
    @RateLimited(calls = 60)
    SetupSessionResponse session(@CurrentOrganization int organizationId, @CurrentUser int userId,
            @InstanceAddress String backendUrl) {
        return setupService.session(organizationId, userId, backendUrl);
    }

    @PutMapping("/plan")
    @RateLimited(calls = 20)
    StatusResponse submit(@CurrentOrganization int organizationId, @CurrentUser int userId, @RequestBody SetupPlan plan) {
        setupService.submit(organizationId, userId, plan);
        return new StatusResponse("pending");
    }

    @GetMapping("/plan")
    @RateLimited(calls = 60)
    SetupPlanStatusResponse status(@CurrentOrganization int organizationId, @CurrentUser int userId,
            @InstanceAddress String backendUrl) {
        return setupService.status(organizationId, userId, backendUrl);
    }
}
