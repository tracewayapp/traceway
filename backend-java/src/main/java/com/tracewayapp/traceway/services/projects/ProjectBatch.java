package com.tracewayapp.traceway.services.projects;

import com.tracewayapp.traceway.db.AfterCommit;
import com.tracewayapp.traceway.dto.projects.NewProject;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.repositories.transactional.ProjectRepository;
import com.tracewayapp.traceway.services.accounts.PlanLimits;
import com.tracewayapp.traceway.util.Strings;
import com.tracewayapp.traceway.util.Uuids;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Creates several projects of an organization, all or none, and takes those that exist under the same name and framework as
 * they are: for the batch endpoint and for a setup plan somebody approved.
 */
@Service
public class ProjectBatch {
    public static final int MAX_PROJECTS = 20;

    private static final String CREATED = "created";
    private static final String EXISTING = "existing";

    private final ProjectRepository projectRepository;
    private final ProjectCreation projectCreation;
    private final PlanLimits planLimits;
    private final ProjectCache projectCache;

    ProjectBatch(ProjectRepository projectRepository, ProjectCreation projectCreation, PlanLimits planLimits,
            ProjectCache projectCache) {
        this.projectRepository = projectRepository;
        this.projectCreation = projectCreation;
        this.planLimits = planLimits;
        this.projectCache = projectCache;
    }

    /** @param status {@code created} or {@code existing} */
    public record Result(Project project, String status) {}

    @Transactional
    public List<Result> create(int organizationId, int userId, List<NewProject> projects) {
        List<NewProject> wanted = checked(projects);
        Map<String, Project> byName = new HashMap<>();
        for (Project project : projectRepository.findByOrganizationId(organizationId)) {
            byName.put(project.name(), project);
        }
        List<Result> results = new ArrayList<>(wanted.size());
        for (NewProject project : wanted) {
            Project existing = byName.get(project.name());
            if (existing != null) {
                results.add(new Result(reuse(existing, project), EXISTING));
                continue;
            }
            planLimits.checkProjects(organizationId);
            Project created = projectCreation.create(project.name(), project.framework(), organizationId, userId);
            byName.put(created.name(), created);
            results.add(new Result(created, CREATED));
        }
        return results;
    }

    private static List<NewProject> checked(List<NewProject> projects) {
        if (projects.isEmpty()) {
            throw ApiException.invalid("At least one project is required");
        }
        if (projects.size() > MAX_PROJECTS) {
            throw ApiException.invalid("At most 20 projects per request");
        }
        return projects.stream().map(ProjectBatch::checked).toList();
    }

    private static NewProject checked(NewProject project) {
        NewProject trimmed = project == null ? new NewProject("", "")
                : new NewProject(Strings.trimSpace(project.name()), project.framework());
        ProjectValidation.checkNew(trimmed.name(), trimmed.framework(), "Invalid framework received in batch create");
        return trimmed;
    }

    private Project reuse(Project existing, NewProject wanted) {
        if (!existing.framework().equals(wanted.framework())) {
            throw ApiException.invalid("Project " + wanted.name() + " already exists with framework " + existing.framework()
                    + "; requested " + wanted.framework());
        }
        if (existing.sourceMapToken() != null || !Project.uploadsBuildArtifacts(existing.framework())) {
            return existing;
        }
        return withUploadToken(existing);
    }

    /** Gives a project from before upload tokens its first one, unless another request just did. */
    private Project withUploadToken(Project project) {
        String token = Uuids.secureToken();
        if (!projectRepository.setMissingSourceMapToken(project.id(), token)) {
            return projectRepository.findById(project.id()).orElseThrow();
        }
        AfterCommit.run(() -> projectCache.updateSourceMapToken(project.id(), token));
        return project.withSourceMapToken(token);
    }
}
