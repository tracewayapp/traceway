package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.MessageResponse;
import com.tracewayapp.traceway.dto.accounts.InvitationResponse;
import com.tracewayapp.traceway.dto.accounts.InviteRequest;
import com.tracewayapp.traceway.security.CurrentOrganization;
import com.tracewayapp.traceway.security.CurrentUser;
import com.tracewayapp.traceway.security.OrganizationAccess;
import com.tracewayapp.traceway.services.accounts.InvitationService;
import com.tracewayapp.traceway.web.argument.PathId;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** The invitations of an organization, for its administrators. */
@RestController
@RequestMapping("/api/organizations/{organizationId}/invitations")
@OrganizationAccess(admin = true)
class OrganizationInvitationController {
    private final InvitationService invitationService;

    OrganizationInvitationController(InvitationService invitationService) {
        this.invitationService = invitationService;
    }

    @GetMapping
    List<InvitationResponse> list(@CurrentOrganization int organizationId) {
        return InvitationResponse.listOf(invitationService.list(organizationId));
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    MessageResponse invite(@CurrentOrganization int organizationId, @CurrentUser int userId,
            @Valid @RequestBody InviteRequest request) {
        invitationService.invite(organizationId, userId, request);
        return new MessageResponse("Invitation sent");
    }

    @DeleteMapping("/{id}")
    MessageResponse revoke(@CurrentOrganization int organizationId, @PathId("invitation ID") int id) {
        invitationService.revoke(organizationId, id);
        return new MessageResponse("Invitation revoked");
    }
}
