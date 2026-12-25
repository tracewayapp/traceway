package com.tracewayapp.traceway.services.overview;

import com.tracewayapp.traceway.repositories.transactional.ProjectRepository;
import java.util.List;
import java.util.UUID;

/** A project of the organization an overview reads. */
record OverviewProject(UUID id, String name) {
    static List<OverviewProject> of(ProjectRepository projectRepository, int organizationId) {
        return projectRepository.findByOrganizationId(organizationId).stream()
                .map(project -> new OverviewProject(project.id(), project.name())).toList();
    }
}
