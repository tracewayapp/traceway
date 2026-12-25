package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.PageRequest;
import com.tracewayapp.traceway.dto.PageResponse;
import com.tracewayapp.traceway.dto.accounts.AgentAccessRequest;
import com.tracewayapp.traceway.dto.accounts.AgentAccessResponse;
import com.tracewayapp.traceway.dto.accounts.AgentWriteEventResponse;
import com.tracewayapp.traceway.dto.accounts.CreateOrganizationRequest;
import com.tracewayapp.traceway.dto.accounts.InvitationResponse;
import com.tracewayapp.traceway.dto.accounts.OrganizationMemberResponse;
import com.tracewayapp.traceway.dto.accounts.OrganizationResponse;
import com.tracewayapp.traceway.dto.accounts.OrganizationSettingsResponse;
import com.tracewayapp.traceway.dto.accounts.TimezoneRequest;
import com.tracewayapp.traceway.dto.accounts.TimezoneResponse;
import com.tracewayapp.traceway.dto.accounts.UserOrganizationResponse;
import com.tracewayapp.traceway.models.accounts.Organization;
import com.tracewayapp.traceway.security.CurrentOrganization;
import com.tracewayapp.traceway.security.CurrentUser;
import com.tracewayapp.traceway.security.OrganizationAccess;
import com.tracewayapp.traceway.security.SignedIn;
import com.tracewayapp.traceway.services.accounts.InvitationService;
import com.tracewayapp.traceway.services.accounts.MemberService;
import com.tracewayapp.traceway.services.accounts.OrganizationService;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Organizations, and the settings of one for its administrators. */
@RestController
@RequestMapping("/api/organizations")
@OrganizationAccess(admin = true)
class OrganizationController {
    private final OrganizationService organizationService;
    private final MemberService memberService;
    private final InvitationService invitationService;

    OrganizationController(OrganizationService organizationService, MemberService memberService,
            InvitationService invitationService) {
        this.organizationService = organizationService;
        this.memberService = memberService;
        this.invitationService = invitationService;
    }

    @PostMapping
    @SignedIn
    @ResponseStatus(HttpStatus.CREATED)
    UserOrganizationResponse create(@CurrentUser int userId, @RequestBody CreateOrganizationRequest request) {
        return UserOrganizationResponse.of(organizationService.create(userId, request));
    }

    @GetMapping("/{organizationId}/settings")
    OrganizationSettingsResponse settings(@CurrentOrganization int organizationId, @CurrentUser int userId) {
        Organization organization = organizationService.get(organizationId);
        return new OrganizationSettingsResponse(OrganizationResponse.of(organization),
                OrganizationMemberResponse.listOf(memberService.list(organizationId)),
                InvitationResponse.listOf(invitationService.list(organizationId)), memberService.roleOf(organizationId, userId),
                organizationService.allowsAgentWrites(organizationId));
    }

    @PutMapping("/{organizationId}/settings")
    TimezoneResponse setTimezone(@CurrentOrganization int organizationId, @Valid @RequestBody TimezoneRequest request) {
        organizationService.setTimezone(organizationId, request.timezone());
        return new TimezoneResponse(request.timezone());
    }

    @PutMapping("/{organizationId}/agent-access")
    AgentAccessResponse setAgentAccess(@CurrentOrganization int organizationId, @Valid @RequestBody AgentAccessRequest request) {
        organizationService.allowAgentWrites(organizationId, request.agentWriteEnabled());
        return new AgentAccessResponse(request.agentWriteEnabled());
    }

    @GetMapping("/{organizationId}/agent-activity")
    PageResponse<AgentWriteEventResponse> agentActivity(@CurrentOrganization int organizationId, PageRequest page) {
        List<AgentWriteEventResponse> events = organizationService.agentWrites(organizationId, page).stream()
                .map(AgentWriteEventResponse::of).toList();
        return PageResponse.of(events, page, organizationService.countAgentWrites(organizationId));
    }
}
