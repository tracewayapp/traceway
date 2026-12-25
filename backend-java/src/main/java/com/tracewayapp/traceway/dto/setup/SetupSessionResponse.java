package com.tracewayapp.traceway.dto.setup;

import com.tracewayapp.traceway.models.projects.Project;
import java.util.List;
import java.util.UUID;

/** What a setup agent works with: the organization, who sent it, and the projects that are there already. */
public record SetupSessionResponse(int organizationId, String organizationName, String email, String backendUrl,
        List<ExistingProject> projects) {

    public record ExistingProject(UUID id, String name, String framework) {
        public static ExistingProject of(Project project) {
            return new ExistingProject(project.id(), project.name(), project.framework());
        }
    }
}
