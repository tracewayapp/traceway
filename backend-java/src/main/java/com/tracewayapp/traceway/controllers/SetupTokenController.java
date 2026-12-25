package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.setup.CreateSetupTokenRequest;
import com.tracewayapp.traceway.dto.setup.CreatedSetupTokenResponse;
import com.tracewayapp.traceway.security.CurrentUser;
import com.tracewayapp.traceway.security.SignedIn;
import com.tracewayapp.traceway.services.setup.SetupTokenService;
import com.tracewayapp.traceway.web.argument.InstanceAddress;
import com.tracewayapp.traceway.web.limits.RateLimited;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** The token that the dashboard puts into its setup prompt. */
@RestController
@SignedIn
class SetupTokenController {
    private final SetupTokenService setupTokenService;

    SetupTokenController(SetupTokenService setupTokenService) {
        this.setupTokenService = setupTokenService;
    }

    @PostMapping("/api/setup-tokens")
    @RateLimited(calls = 10, minutes = 60, by = RateLimited.Client.USER)
    @ResponseStatus(HttpStatus.CREATED)
    CreatedSetupTokenResponse create(@CurrentUser int userId, @InstanceAddress String backendUrl,
            @Valid @RequestBody CreateSetupTokenRequest request) {
        return setupTokenService.create(request.organizationId(), userId, backendUrl);
    }
}
