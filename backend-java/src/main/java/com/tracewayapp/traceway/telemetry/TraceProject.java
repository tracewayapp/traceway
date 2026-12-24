package com.tracewayapp.traceway.telemetry;

import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.projects.Project;
import com.tracewayapp.traceway.projects.ProjectRepository;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** A project a whole trace is read from. */
record TraceProject(UUID id, String name) {
    /**
     * Every project of the current project's organization: services of one trace usually report to different projects, and
     * membership of the organization grants read access to each. Other organizations of the same user stay out.
     */
    static List<TraceProject> readable(Db db, ProjectRepository projectRepository, Ctx c) {
        UUID current = AuthContext.projectId(c);
        List<Project> projects = db.transaction(tx -> projectRepository.findByUserId(tx, AuthContext.userId(c)));
        Integer organization = projects.stream().filter(project -> project.id().equals(current)).map(Project::organizationId)
                .filter(Objects::nonNull).findFirst().orElse(null);
        List<TraceProject> readable = projects.stream()
                .filter(project -> project.id().equals(current)
                        || organization != null && organization.equals(project.organizationId()))
                .map(project -> new TraceProject(project.id(), project.name())).toList();
        return readable.isEmpty() ? List.of(new TraceProject(current, "")) : readable;
    }
}
