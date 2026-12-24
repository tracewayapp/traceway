package com.tracewayapp.traceway.alerting;

import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.projects.Project;
import com.tracewayapp.traceway.projects.ProjectRepository;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.util.UUID;

/** What messages call a project. */
@Singleton
final class ProjectNames {
    private final ProjectRepository projectRepository;
    private final Db db;

    @Inject
    ProjectNames(ProjectRepository projectRepository, Db db) {
        this.projectRepository = projectRepository;
        this.db = db;
    }

    /** Empty when the project is gone. */
    String of(UUID projectId) {
        try {
            return db.transaction(tx -> projectRepository.findById(tx, projectId)).map(Project::name).orElse("");
        } catch (RuntimeException e) {
            return "";
        }
    }
}
