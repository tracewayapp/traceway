package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.MessageResponse;
import com.tracewayapp.traceway.dto.oncall.EscalationPolicyListResponse;
import com.tracewayapp.traceway.dto.oncall.EscalationPolicyRequest;
import com.tracewayapp.traceway.dto.oncall.EscalationPolicyResponse;
import com.tracewayapp.traceway.security.AgentAccess;
import com.tracewayapp.traceway.security.CurrentOrganization;
import com.tracewayapp.traceway.security.CurrentProject;
import com.tracewayapp.traceway.security.CurrentUser;
import com.tracewayapp.traceway.security.OrganizationAccess;
import com.tracewayapp.traceway.security.ProjectAccess;
import com.tracewayapp.traceway.services.oncall.EscalationPolicyService;
import com.tracewayapp.traceway.web.argument.DeferredBody;
import com.tracewayapp.traceway.web.argument.PathId;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Whom the pages of an organization go to. */
@RestController
class EscalationPolicyController {
    private static final String POLICIES = "/api/organizations/{organizationId}/escalation-policies";

    private final EscalationPolicyService escalationPolicyService;

    EscalationPolicyController(EscalationPolicyService escalationPolicyService) {
        this.escalationPolicyService = escalationPolicyService;
    }

    /** What the members of a project can choose from for a channel. */
    @GetMapping("/api/escalation-policies")
    @AgentAccess
    @ProjectAccess
    EscalationPolicyListResponse listForProject(@CurrentProject UUID projectId) {
        return EscalationPolicyListResponse.of(escalationPolicyService.listForProject(projectId));
    }

    @GetMapping(POLICIES)
    @AgentAccess
    @OrganizationAccess
    EscalationPolicyListResponse list(@CurrentOrganization int organizationId) {
        return EscalationPolicyListResponse.of(escalationPolicyService.list(organizationId));
    }

    @PostMapping(POLICIES)
    @AgentAccess(write = true)
    @OrganizationAccess(admin = true)
    @ResponseStatus(HttpStatus.CREATED)
    EscalationPolicyResponse create(@CurrentOrganization int organizationId, @CurrentUser int userId,
            @Valid @RequestBody EscalationPolicyRequest request) {
        return EscalationPolicyResponse.of(escalationPolicyService.create(organizationId, userId, request));
    }

    @PutMapping(POLICIES + "/{id}")
    @AgentAccess(write = true)
    @OrganizationAccess(admin = true)
    EscalationPolicyResponse update(@CurrentOrganization int organizationId, @PathId("policy ID") int id,
            DeferredBody<EscalationPolicyRequest> body) {
        return EscalationPolicyResponse.of(escalationPolicyService.update(organizationId, id, body));
    }

    @DeleteMapping(POLICIES + "/{id}")
    @AgentAccess(write = true)
    @OrganizationAccess(admin = true)
    MessageResponse delete(@CurrentOrganization int organizationId, @PathId("policy ID") int id) {
        escalationPolicyService.delete(organizationId, id);
        return new MessageResponse("Escalation policy deleted");
    }
}
