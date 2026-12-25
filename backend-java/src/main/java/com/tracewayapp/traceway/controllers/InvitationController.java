package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.accounts.AcceptInvitationRequest;
import com.tracewayapp.traceway.dto.accounts.InvitationAcceptedResponse;
import com.tracewayapp.traceway.dto.accounts.InvitationInfoResponse;
import com.tracewayapp.traceway.dto.accounts.JoinedOrganizationResponse;
import com.tracewayapp.traceway.dto.accounts.LoginResponse;
import com.tracewayapp.traceway.dto.accounts.MyInvitationsResponse;
import com.tracewayapp.traceway.dto.projects.ProjectResponse;
import com.tracewayapp.traceway.security.Anyone;
import com.tracewayapp.traceway.security.BearerIdentity;
import com.tracewayapp.traceway.security.CurrentUser;
import com.tracewayapp.traceway.security.SignedIn;
import com.tracewayapp.traceway.services.accounts.JoinService;
import com.tracewayapp.traceway.web.argument.InstanceAddress;
import com.tracewayapp.traceway.web.argument.PathId;
import com.tracewayapp.traceway.web.limits.MaxBody;
import com.tracewayapp.traceway.web.limits.RateLimited;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Invitations for whoever they were sent to. */
@RestController
@RequestMapping("/api")
@SignedIn
class InvitationController {
    private final JoinService joinService;

    InvitationController(JoinService joinService) {
        this.joinService = joinService;
    }

    @GetMapping("/invitations/{token}")
    @Anyone
    @RateLimited(calls = 30)
    InvitationInfoResponse info(@PathVariable String token) {
        return joinService.info(token);
    }

    @PostMapping("/invitations/{token}/accept")
    @Anyone
    @RateLimited(calls = 10)
    @MaxBody(MaxBody.FORM)
    @ResponseStatus(HttpStatus.CREATED)
    LoginResponse register(@PathVariable String token, @InstanceAddress String backendUrl,
            @Valid @RequestBody AcceptInvitationRequest request) {
        return joinService.register(token, request, backendUrl);
    }

    @PostMapping("/invitations/{token}/accept-existing")
    InvitationAcceptedResponse accept(@PathVariable String token, @CurrentUser BearerIdentity caller,
            @InstanceAddress String backendUrl) {
        return new InvitationAcceptedResponse("You have joined the organization",
                ProjectResponse.listOf(joinService.accept(token, caller), backendUrl));
    }

    @GetMapping("/me/invitations")
    MyInvitationsResponse mine(@CurrentUser int userId) {
        return joinService.mine(userId);
    }

    @PostMapping("/me/invitations/{id}/accept")
    JoinedOrganizationResponse acceptMine(@CurrentUser int userId, @PathId("invitation ID") int id,
            @InstanceAddress String backendUrl) {
        return joinService.acceptMine(userId, id, backendUrl);
    }
}
