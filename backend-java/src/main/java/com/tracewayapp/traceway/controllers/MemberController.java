package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.MessageResponse;
import com.tracewayapp.traceway.dto.accounts.MemberProjectRolesResponse;
import com.tracewayapp.traceway.dto.accounts.MemberRoleRequest;
import com.tracewayapp.traceway.dto.accounts.OrganizationMemberResponse;
import com.tracewayapp.traceway.dto.accounts.ProjectRoleRequest;
import com.tracewayapp.traceway.security.AgentAccess;
import com.tracewayapp.traceway.security.CurrentOrganization;
import com.tracewayapp.traceway.security.CurrentUser;
import com.tracewayapp.traceway.security.OrganizationAccess;
import com.tracewayapp.traceway.services.accounts.MemberService;
import com.tracewayapp.traceway.web.argument.PathId;
import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** The members of an organization, for its administrators. */
@RestController
@RequestMapping("/api/organizations/{organizationId}/members")
@OrganizationAccess(admin = true)
class MemberController {
    private final MemberService memberService;

    MemberController(MemberService memberService) {
        this.memberService = memberService;
    }

    @GetMapping
    @AgentAccess
    List<OrganizationMemberResponse> list(@CurrentOrganization int organizationId) {
        return OrganizationMemberResponse.listOf(memberService.list(organizationId));
    }

    @PutMapping("/{userId}")
    MessageResponse setRole(@CurrentOrganization int organizationId, @CurrentUser int callerId, @PathId("user ID") int userId,
            @Valid @RequestBody MemberRoleRequest request) {
        memberService.setRole(organizationId, callerId, userId, request.role());
        return new MessageResponse("Role updated");
    }

    @DeleteMapping("/{userId}")
    MessageResponse remove(@CurrentOrganization int organizationId, @CurrentUser int callerId, @PathId("user ID") int userId) {
        memberService.remove(organizationId, callerId, userId);
        return new MessageResponse("Member removed");
    }

    @GetMapping("/{userId}/project-roles")
    MemberProjectRolesResponse projectRoles(@CurrentOrganization int organizationId, @PathId("user ID") int userId) {
        return memberService.projectRoles(organizationId, userId);
    }

    @PutMapping("/{userId}/project-roles/{projectId}")
    MessageResponse setProjectRole(@CurrentOrganization int organizationId, @PathId("user ID") int userId,
            @PathId("project ID") UUID projectId, @Valid @RequestBody ProjectRoleRequest request) {
        memberService.setProjectRole(organizationId, userId, projectId, request.role());
        return new MessageResponse("Project role updated");
    }
}
