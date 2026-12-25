package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.MessageResponse;
import com.tracewayapp.traceway.dto.oncall.TeamListResponse;
import com.tracewayapp.traceway.dto.oncall.TeamMembersRequest;
import com.tracewayapp.traceway.dto.oncall.TeamProjectsRequest;
import com.tracewayapp.traceway.dto.oncall.TeamRequest;
import com.tracewayapp.traceway.dto.oncall.TeamResponse;
import com.tracewayapp.traceway.security.AgentAccess;
import com.tracewayapp.traceway.security.CurrentOrganization;
import com.tracewayapp.traceway.security.OrganizationAccess;
import com.tracewayapp.traceway.services.oncall.TeamService;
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
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** The teams of an organization. */
@RestController
@RequestMapping("/api/organizations/{organizationId}/teams")
@OrganizationAccess(admin = true)
class TeamController {
    private final TeamService teamService;

    TeamController(TeamService teamService) {
        this.teamService = teamService;
    }

    @GetMapping
    @AgentAccess
    @OrganizationAccess
    TeamListResponse list(@CurrentOrganization int organizationId) {
        return new TeamListResponse(teamService.list(organizationId));
    }

    @PostMapping
    @AgentAccess(write = true)
    @ResponseStatus(HttpStatus.CREATED)
    TeamResponse create(@CurrentOrganization int organizationId, @Valid @RequestBody TeamRequest request) {
        return TeamResponse.of(teamService.create(organizationId, request));
    }

    @PutMapping("/{teamId}")
    @AgentAccess(write = true)
    TeamResponse update(@CurrentOrganization int organizationId, @PathId("team ID") int teamId, DeferredBody<TeamRequest> body) {
        return TeamResponse.of(teamService.update(organizationId, teamId, body));
    }

    @DeleteMapping("/{teamId}")
    @AgentAccess(write = true)
    MessageResponse delete(@CurrentOrganization int organizationId, @PathId("team ID") int teamId) {
        teamService.delete(organizationId, teamId);
        return new MessageResponse("Team deleted");
    }

    @PutMapping("/{teamId}/members")
    @AgentAccess(write = true)
    MessageResponse setMembers(@CurrentOrganization int organizationId, @PathId("team ID") int teamId,
            DeferredBody<TeamMembersRequest> body) {
        teamService.setMembers(organizationId, teamId, () -> body.get().userIds());
        return new MessageResponse("Members updated");
    }

    @PutMapping("/{teamId}/projects")
    @AgentAccess(write = true)
    MessageResponse setProjects(@CurrentOrganization int organizationId, @PathId("team ID") int teamId,
            DeferredBody<TeamProjectsRequest> body) {
        teamService.setProjects(organizationId, teamId, () -> body.get().projectIds());
        return new MessageResponse("Projects updated");
    }
}
