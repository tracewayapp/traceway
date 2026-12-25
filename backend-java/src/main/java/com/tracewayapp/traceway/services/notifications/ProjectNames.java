package com.tracewayapp.traceway.services.notifications;

import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.repositories.transactional.ProjectRepository;
import java.util.UUID;
import org.springframework.stereotype.Service;

/** What messages call a project. */
@Service
class ProjectNames {
    private final ProjectRepository projectRepository;
    private final Db db;

    ProjectNames(ProjectRepository projectRepository, Db db) {
        this.projectRepository = projectRepository;
        this.db = db;
    }

    /** Empty when the project is gone. */
    String of(UUID projectId) {
        try {
            return db.transaction(() -> projectRepository.findById(projectId)).map(Project::name).orElse("");
        } catch (RuntimeException e) {
            return "";
        }
    }
}
