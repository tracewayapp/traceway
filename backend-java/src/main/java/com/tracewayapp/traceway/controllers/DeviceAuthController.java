package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.StatusResponse;
import com.tracewayapp.traceway.dto.authserver.DeviceAuthorizationResponse;
import com.tracewayapp.traceway.dto.authserver.DeviceDecisionRequest;
import com.tracewayapp.traceway.dto.authserver.DeviceLookupResponse;
import com.tracewayapp.traceway.dto.authserver.OAuthErrorResponse;
import com.tracewayapp.traceway.dto.authserver.TokenRequest;
import com.tracewayapp.traceway.security.Anyone;
import com.tracewayapp.traceway.security.CurrentUser;
import com.tracewayapp.traceway.security.SignedIn;
import com.tracewayapp.traceway.services.authserver.DeviceFlow;
import com.tracewayapp.traceway.services.authserver.OAuthError;
import com.tracewayapp.traceway.web.ApiRequest;
import com.tracewayapp.traceway.web.argument.OAuthParameters;
import com.tracewayapp.traceway.web.limits.MaxBody;
import com.tracewayapp.traceway.web.limits.RateLimited;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Logins that a client without a browser starts and a signed-in user approves. {@link TokenController} hands out the tokens. */
@RestController
@SignedIn
class DeviceAuthController {
    private final DeviceFlow deviceFlow;

    DeviceAuthController(DeviceFlow deviceFlow) {
        this.deviceFlow = deviceFlow;
    }

    @PostMapping("/api/auth/device/authorize")
    @Anyone
    @RateLimited(calls = 10)
    @MaxBody(MaxBody.FORM)
    ResponseEntity<DeviceAuthorizationResponse> start(@OAuthParameters(required = false) TokenRequest parameters,
            ApiRequest request) throws OAuthError {
        return OAuthAnswers.uncached(HttpStatus.OK, deviceFlow.start(parameters.clientId(), request.origin()));
    }

    @ExceptionHandler
    ResponseEntity<OAuthErrorResponse> refused(OAuthError error) {
        return OAuthAnswers.refusal(error);
    }

    @GetMapping("/api/device")
    DeviceLookupResponse lookup(@CurrentUser int userId, @RequestParam(name = "user_code", defaultValue = "") String userCode) {
        return deviceFlow.lookup(userCode, userId);
    }

    @PostMapping("/api/device/approve")
    StatusResponse approve(@CurrentUser int userId, @RequestBody DeviceDecisionRequest request) {
        deviceFlow.approve(request.userCode(), userId);
        return new StatusResponse("approved");
    }

    @PostMapping("/api/device/deny")
    StatusResponse deny(@RequestBody DeviceDecisionRequest request) {
        deviceFlow.deny(request.userCode());
        return new StatusResponse("denied");
    }
}
