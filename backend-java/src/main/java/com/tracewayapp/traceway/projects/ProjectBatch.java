package com.tracewayapp.traceway.projects;

import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.projects.ProjectController.BatchProjectInput;
import com.tracewayapp.traceway.projects.ProjectController.BatchProjectResponseItem;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jdbi.v3.core.Handle;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code project_batch.go}: creates several projects of an organization in one transaction, reusing those that exist
 * under the same name and framework. Behind both the batch endpoint and an approved setup plan.
 */
@Singleton
public final class ProjectBatch {
    public static final int MAX_PROJECTS = 20;

    private final ProjectRepository projectRepository;
    private final InstanceUrl instanceUrl;
    private final ProjectHooks projectHooks;
    private final ProjectCache projectCache;

    @Inject
    ProjectBatch(ProjectRepository projectRepository, InstanceUrl instanceUrl, ProjectHooks projectHooks,
            ProjectCache projectCache) {
        this.projectRepository = projectRepository;
        this.instanceUrl = instanceUrl;
        this.projectHooks = projectHooks;
        this.projectCache = projectCache;
    }

    /** @param status {@code created} or {@code existing} */
    public record Result(Project project, String status, boolean uploadTokenAdded) {}

    /** The batch breaks a rule or a plan limit; the message is the 422 answer. */
    public static final class RejectedException extends Exception {
        RejectedException(String message) {
            super(message);
        }
    }

    public List<Result> create(Handle tx, int organizationId, int userId, List<BatchProjectInput> inputs) throws Exception {
        List<BatchProjectInput> requested = validate(inputs);
        Map<String, Project> byName = new HashMap<>();
        for (Project p : projectRepository.findByOrganizationId(tx, organizationId)) {
            byName.put(p.name(), p);
        }
        List<Result> results = new ArrayList<>(requested.size());
        for (BatchProjectInput in : requested) {
            Project existing = byName.get(in.name());
            if (existing != null) {
                results.add(reuse(tx, existing, in));
                continue;
            }
            try {
                projectHooks.checkLimit(tx, organizationId);
            } catch (ProjectHooks.LimitExceededException e) {
                throw new RejectedException(e.getMessage());
            }
            Project created = projectRepository.createWithOrganization(tx, in.name(), in.framework(), organizationId);
            projectHooks.populateDashboards(tx, created, userId);
            byName.put(created.name(), created);
            results.add(new Result(created, "created", false));
        }
        return results;
    }

    private static List<BatchProjectInput> validate(List<BatchProjectInput> inputs) throws RejectedException {
        if (inputs.isEmpty()) {
            throw new RejectedException("At least one project is required");
        }
        if (inputs.size() > MAX_PROJECTS) {
            throw new RejectedException("At most 20 projects per request");
        }
        List<BatchProjectInput> cleaned = new ArrayList<>(inputs.size());
        for (BatchProjectInput in : inputs) {
            String name = in == null ? "" : in.name().strip();
            String problem = ProjectValidation.validateName(name);
            if (problem.isEmpty() && !ProjectValidation.VALID_FRAMEWORKS.contains(in.framework())) {
                problem = ProjectValidation.INVALID_FRAMEWORK;
            }
            if (!problem.isEmpty()) {
                throw new RejectedException(problem);
            }
            cleaned.add(new BatchProjectInput(name, in.framework()));
        }
        return cleaned;
    }

    private Result reuse(Handle tx, Project existing, BatchProjectInput in) throws RejectedException {
        if (!existing.framework().equals(in.framework())) {
            throw new RejectedException("Project " + in.name() + " already exists with framework " + existing.framework()
                    + "; requested " + in.framework());
        }
        if (existing.sourceMapToken() != null || !Project.uploadsBuildArtifacts(existing.framework())) {
            return new Result(existing, "existing", false);
        }
        var ensured = projectRepository.ensureSourceMapToken(tx, existing.id());
        return new Result(existing.withSourceMapToken(ensured.token()), "existing", ensured.added());
    }

    /** {@code cacheCreatedProjectsOnCommit}. */
    public void cacheOnCommit(Ctx c, List<Result> results) {
        Db.onCommit(c, () -> {
            for (Result r : results) {
                if (r.status().equals("created")) {
                    projectCache.addProject(r.project());
                } else if (r.uploadTokenAdded()) {
                    projectCache.updateSourceMapToken(r.project().id(), r.project().sourceMapToken());
                }
            }
        });
    }

    public List<BatchProjectResponseItem> response(Ctx c, List<Result> results) {
        String url = instanceUrl.of(c);
        return results.stream().map(r -> item(r.project(), r.status(), url)).toList();
    }

    public static BatchProjectResponseItem item(Project p, String status, String backendUrl) {
        return new BatchProjectResponseItem(p.id(), p.name(), p.framework(), p.token(), p.sourceMapToken(), backendUrl, status);
    }
}
