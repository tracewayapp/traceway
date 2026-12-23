package com.tracewayapp.traceway.telemetry.overview;

import com.tracewayapp.traceway.projects.Project;
import com.tracewayapp.traceway.projects.ProjectRepository;
import java.util.List;
import java.util.UUID;
import org.jdbi.v3.core.Handle;

/** A project of the organization an overview reads. */
record OverviewProject(UUID id, String name) {
    static List<OverviewProject> of(Handle tx, int organizationId) {
        return ProjectRepository.get().findByOrganizationId(tx, organizationId).stream()
                .map((Project project) -> new OverviewProject(project.id(), project.name())).toList();
    }
}
