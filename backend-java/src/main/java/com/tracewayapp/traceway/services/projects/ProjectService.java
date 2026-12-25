package com.tracewayapp.traceway.services.projects;

import com.tracewayapp.traceway.db.AfterCommit;
import com.tracewayapp.traceway.dto.projects.CreateProjectRequest;
import com.tracewayapp.traceway.dto.projects.NewProject;
import com.tracewayapp.traceway.dto.projects.UpdateProjectRequest;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.models.projects.UserProject;
import com.tracewayapp.traceway.repositories.transactional.OrganizationRepository;
import com.tracewayapp.traceway.repositories.transactional.ProjectRepository;
import com.tracewayapp.traceway.services.accounts.OrganizationRoles;
import com.tracewayapp.traceway.services.accounts.PlanLimits;
import com.tracewayapp.traceway.services.outbox.Outbox;
import com.tracewayapp.traceway.util.Uuids;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** The projects of the signed-in user. */
@Service
public class ProjectService {
    private final ProjectRepository projectRepository;
    private final OrganizationRepository organizationRepository;
    private final OrganizationRoles organizationRoles;
    private final ProjectCreation projectCreation;
    private final ProjectBatch projectBatch;
    private final PlanLimits planLimits;
    private final ProjectCache projectCache;
    private final Outbox outbox;

    ProjectService(ProjectRepository projectRepository, OrganizationRepository organizationRepository,
            OrganizationRoles organizationRoles, ProjectCreation projectCreation, ProjectBatch projectBatch,
            PlanLimits planLimits, ProjectCache projectCache, Outbox outbox) {
        this.projectRepository = projectRepository;
        this.organizationRepository = organizationRepository;
        this.organizationRoles = organizationRoles;
        this.projectCreation = projectCreation;
        this.projectBatch = projectBatch;
        this.planLimits = planLimits;
        this.projectCache = projectCache;
        this.outbox = outbox;
    }

    public List<UserProject> list(int userId) {
        return projectRepository.findByUserIdWithRoles(userId);
    }

    /** Creates a project in the organization the request names, or in that of the current project. */
    @Transactional
    public UserProject create(UUID currentProjectId, int userId, CreateProjectRequest request) {
        ProjectValidation.checkNew(request.name(), request.framework(), "Invalid framework received");
        int organizationId = request.organizationId() != null ? request.organizationId()
                : require(currentProjectId).organizationId();
        String role = organizationRepository.getUserRole(organizationId, userId);
        if (role.isEmpty() || role.equals(OrganizationRoles.READ_ONLY)) {
            throw ApiException.forbidden("You don't have permission to create projects in this organization");
        }
        planLimits.checkProjects(organizationId);
        Project project = projectCreation.create(request.name(), request.framework(), organizationId, userId);
        return new UserProject(project, role);
    }

    /** Creates the projects the organization does not have yet, and answers them all. */
    @Transactional
    public List<ProjectBatch.Result> createAll(int organizationId, int userId, List<NewProject> projects) {
        organizationRoles.requireWriter(organizationId, userId);
        return projectBatch.create(organizationId, userId, projects);
    }

    @Transactional
    public Project update(UUID id, UpdateProjectRequest request) {
        ProjectValidation.check(request.name(), request.framework());
        List<String> healthcheckPaths = ProjectSettings.healthcheckPaths(request.healthcheckPaths());
        List<String> profileLabels = ProjectSettings.profileLabels(request.profileLabelAllowlist());
        List<String> flaggedTerms = ProjectSettings.flaggedTerms(request.aiFlaggedTerms());
        List<String> flaggedLanguages = ProjectSettings.flaggedLanguages(request.aiFlaggedLanguages());
        Project before = require(id);
        Project project = new Project(id, request.name(), before.token(), request.framework(), before.organizationId(),
                before.createdAt(), before.sourceMapToken(),
                given(request.dropHealthyHealthchecks(), before.dropHealthyHealthchecks()),
                given(healthcheckPaths, before.healthcheckPaths()), given(profileLabels, before.profileLabelAllowlist()),
                given(flaggedTerms, before.aiFlaggedTerms()), given(flaggedLanguages, before.aiFlaggedLanguages()));
        projectRepository.updateSettings(project);
        AfterCommit.run(() -> projectCache.updateProject(project));
        return project;
    }

    private static <T> T given(@Nullable T setting, T before) {
        return setting == null ? before : setting;
    }

    /** @param name what the person typed to confirm, which has to be the name of the project */
    @Transactional
    public void delete(UUID id, String name) {
        if (!require(id).name().equals(name)) {
            throw ApiException.invalid("Project name does not match");
        }
        outbox.cancelForProject(id);
        projectRepository.delete(id);
        AfterCommit.run(() -> projectCache.removeProject(id));
    }

    /** Replaces the token for uploads; the one before stops working. */
    @Transactional
    public String renewSourceMapToken(UUID id) {
        String token = Uuids.secureToken();
        projectRepository.setSourceMapToken(id, token);
        AfterCommit.run(() -> projectCache.updateSourceMapToken(id, token));
        return token;
    }

    private Project require(UUID id) {
        return projectRepository.findById(id).orElseThrow();
    }
}
