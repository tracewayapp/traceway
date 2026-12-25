package com.tracewayapp.traceway.services.projects;

import com.tracewayapp.traceway.db.AfterCommit;
import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.repositories.transactional.ProjectRepository;
import com.tracewayapp.traceway.services.dashboards.TemplateInstaller;
import com.tracewayapp.traceway.util.Uuids;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Makes a project together with the dashboards it starts with. Its telemetry is accepted as soon as it is saved. */
@Service
public class ProjectCreation {
    private final ProjectRepository projectRepository;
    private final TemplateInstaller templateInstaller;
    private final ProjectCache projectCache;

    ProjectCreation(ProjectRepository projectRepository, TemplateInstaller templateInstaller, ProjectCache projectCache) {
        this.projectRepository = projectRepository;
        this.templateInstaller = templateInstaller;
        this.projectCache = projectCache;
    }

    @Transactional
    public Project create(String name, String framework, int organizationId, int createdBy) {
        return create(name, framework, organizationId, "", "", createdBy);
    }

    /** With tokens the operator chose; an empty one is generated. */
    @Transactional
    public Project create(String name, String framework, int organizationId, String token, String sourceMapToken, int createdBy) {
        Project project = Project.create(name, framework, organizationId, token.isEmpty() ? Uuids.secureToken() : token,
                uploadToken(sourceMapToken, framework));
        projectRepository.create(project);
        installDefaults(project, createdBy);
        AfterCommit.run(() -> projectCache.addProject(project));
        return project;
    }

    private static String uploadToken(String chosen, String framework) {
        return chosen.isEmpty() && Project.uploadsBuildArtifacts(framework) ? Uuids.secureToken() : chosen;
    }

    private void installDefaults(Project project, int createdBy) {
        templateInstaller.ensureBrowserDefault(project);
        templateInstaller.populateDefaults(project, createdBy);
    }
}
