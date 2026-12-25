package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.EmptyResponse;
import com.tracewayapp.traceway.dto.projects.BatchProjectResponse;
import com.tracewayapp.traceway.dto.projects.BatchProjectsRequest;
import com.tracewayapp.traceway.dto.projects.BatchProjectsResponse;
import com.tracewayapp.traceway.dto.projects.CreateProjectRequest;
import com.tracewayapp.traceway.dto.projects.DeleteProjectRequest;
import com.tracewayapp.traceway.dto.projects.ProjectResponse;
import com.tracewayapp.traceway.dto.projects.SourceMapTokenResponse;
import com.tracewayapp.traceway.dto.projects.UpdateProjectRequest;
import com.tracewayapp.traceway.security.AgentAccess;
import com.tracewayapp.traceway.security.CurrentProject;
import com.tracewayapp.traceway.security.CurrentUser;
import com.tracewayapp.traceway.security.ProjectAccess;
import com.tracewayapp.traceway.security.SignedIn;
import com.tracewayapp.traceway.services.projects.ProjectBatch;
import com.tracewayapp.traceway.services.projects.ProjectService;
import com.tracewayapp.traceway.web.argument.InstanceAddress;
import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** The projects of the signed-in user. The one to change is that of the query string, as for every other endpoint. */
@RestController
@RequestMapping("/api/projects")
class ProjectController {
    private final ProjectService projectService;

    ProjectController(ProjectService projectService) {
        this.projectService = projectService;
    }

    @GetMapping
    @AgentAccess
    @SignedIn
    List<ProjectResponse> list(@CurrentUser int userId, @InstanceAddress String backendUrl) {
        return ProjectResponse.listOf(projectService.list(userId), backendUrl);
    }

    @PostMapping
    @ProjectAccess
    @ResponseStatus(HttpStatus.CREATED)
    ProjectResponse create(@CurrentProject UUID projectId, @CurrentUser int userId, @InstanceAddress String backendUrl,
            @Valid @RequestBody CreateProjectRequest request) {
        return ProjectResponse.of(projectService.create(projectId, userId, request), backendUrl);
    }

    @PostMapping("/batch")
    @SignedIn
    @ResponseStatus(HttpStatus.CREATED)
    BatchProjectsResponse createAll(@CurrentUser int userId, @InstanceAddress String backendUrl,
            @Valid @RequestBody BatchProjectsRequest request) {
        List<ProjectBatch.Result> results = projectService.createAll(request.organizationId(), userId, request.projects());
        return new BatchProjectsResponse(results.stream()
                .map(result -> BatchProjectResponse.of(result.project(), result.status(), backendUrl)).toList());
    }

    @PutMapping
    @ProjectAccess(write = true)
    ProjectResponse update(@CurrentProject UUID projectId, @InstanceAddress String backendUrl,
            @Valid @RequestBody UpdateProjectRequest request) {
        return ProjectResponse.of(projectService.update(projectId, request), "", backendUrl);
    }

    @DeleteMapping
    @ProjectAccess(write = true)
    EmptyResponse delete(@CurrentProject UUID projectId, @Valid @RequestBody DeleteProjectRequest request) {
        projectService.delete(projectId, request.name());
        return EmptyResponse.DONE;
    }

    @PostMapping("/source-map-token")
    @ProjectAccess(write = true)
    SourceMapTokenResponse renewSourceMapToken(@CurrentProject UUID projectId) {
        return new SourceMapTokenResponse(projectService.renewSourceMapToken(projectId));
    }
}
