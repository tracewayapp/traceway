package com.tracewayapp.traceway.services.telemetry;

import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.models.telemetry.TraceProject;
import com.tracewayapp.traceway.repositories.transactional.ProjectRepository;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Service;

/** Finds the projects a whole trace is read from. */
@Service
class TraceProjects {
    private final ProjectRepository projectRepository;

    TraceProjects(ProjectRepository projectRepository) {
        this.projectRepository = projectRepository;
    }

    /**
     * Every project of the current project's organization: services of one trace usually report to different projects, and
     * membership of the organization grants read access to each. Other organizations of the same user stay out.
     */
    List<TraceProject> readable(int userId, UUID projectId) {
        List<Project> projects = projectRepository.findByUserId(userId);
        Integer organization = projects.stream().filter(project -> project.id().equals(projectId)).map(Project::organizationId)
                .filter(Objects::nonNull).findFirst().orElse(null);
        List<TraceProject> readable = projects.stream()
                .filter(project -> project.id().equals(projectId)
                        || organization != null && organization.equals(project.organizationId()))
                .map(project -> new TraceProject(project.id(), project.name())).toList();
        return readable.isEmpty() ? List.of(new TraceProject(projectId, "")) : readable;
    }
}
