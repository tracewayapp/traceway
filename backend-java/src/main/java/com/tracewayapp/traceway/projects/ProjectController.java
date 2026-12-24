package com.tracewayapp.traceway.projects;

import com.tracewayapp.traceway.accounts.OrganizationRepository;
import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.ResourceFiles;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.binding.Binder;
import com.tracewayapp.traceway.http.binding.Required;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.middleware.Bodies;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jdbi.v3.core.Handle;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** {@code project.controller.go} and {@code project_batch.go}. */
@Singleton
public final class ProjectController {
    static final String LABEL_ENDPOINT = "endpoint";

    /** The language packs of {@code services/contentflag/terms}. */
    static final Set<String> LANGUAGES = loadLanguages();

    private final InstanceUrl instanceUrl;
    private final Db db;
    private final ProjectRepository projectRepository;
    private final OrganizationRepository organizationRepository;
    private final ProjectCache projectCache;
    private final ProjectBatch projectBatch;
    private final ProjectHooks projectHooks;

    @Inject
    ProjectController(InstanceUrl instanceUrl, Db db, ProjectRepository projectRepository,
            OrganizationRepository organizationRepository, ProjectCache projectCache, ProjectBatch projectBatch,
            ProjectHooks projectHooks) {
        this.instanceUrl = instanceUrl;
        this.db = db;
        this.projectRepository = projectRepository;
        this.organizationRepository = organizationRepository;
        this.projectCache = projectCache;
        this.projectBatch = projectBatch;
        this.projectHooks = projectHooks;
    }

    private static Set<String> loadLanguages() {
        Set<String> out = new java.util.HashSet<>();
        for (String f : ResourceFiles.list("contentflag/terms")) {
            if (f.endsWith(".txt")) {
                out.add(f.substring(0, f.length() - 4));
            }
        }
        return out;
    }

    public record CreateProjectRequest(String name, @Required String framework, Integer organizationId) {}

    public record UpdateProjectRequest(@Required String name, @Required String framework, Boolean dropHealthyHealthchecks,
                                       List<String> healthcheckPaths, List<String> profileLabelAllowlist,
                                       List<String> aiFlaggedTerms, List<String> aiFlaggedLanguages) {}

    public record DeleteProjectRequest(@Required String name) {}

    public record BatchProjectInput(String name, String framework) {}

    public record BatchCreateProjectsRequest(@Required int organizationId, @Required List<BatchProjectInput> projects) {}

    public record BatchProjectResponseItem(UUID id, String name, String framework, String token,
                                           @OmitEmpty String sourceMapToken, String backendUrl, String status) {}

    static final class Unprocessable extends Exception {
        Unprocessable(String message) {
            super(message);
        }
    }

    public void listProjects(Ctx c) {
        int userId = AuthContext.userId(c);
        c.json(200, instanceUrl.apply(c, db.transaction(tx -> projectRepository.findAllViewsByUserId(tx, userId))));
    }

    public void createProject(Ctx c) throws Exception {
        CreateProjectRequest request;
        try {
            request = c.bindJson(CreateProjectRequest.class);
        } catch (Binder.BindException e) {
            Bodies.rejectBindError(c, e, e.getMessage());
            return;
        }
        String msg = ProjectValidation.validateName(request.name());
        if (!msg.isEmpty()) {
            c.json(422, GoJson.error(msg));
            return;
        }
        if (!ProjectValidation.VALID_FRAMEWORKS.contains(request.framework())) {
            c.json(422, GoJson.error(ProjectValidation.INVALID_FRAMEWORK));
            return;
        }
        UUID projectId = AuthContext.projectId(c);
        int userId = AuthContext.userId(c);
        String[] role = {""};
        Project project;
        try {
            project = db.transaction(tx -> {
                Project current = projectRepository.findById(tx, projectId).orElse(null);
                if (current == null || current.organizationId() == null) {
                    throw new IllegalStateException("current project has no organization");
                }
                int target = request.organizationId() != null ? request.organizationId() : current.organizationId();
                String r = organizationRepository.getUserRole(tx, target, userId);
                if (r.isEmpty() || r.equals("readonly")) {
                    throw new NoAccess();
                }
                role[0] = r;
                projectHooks.checkLimit(tx, target);
                Project p = projectRepository.createWithOrganization(tx, request.name(), request.framework(), target);
                projectHooks.populateDashboards(tx, p, userId);
                return p;
            });
        } catch (NoAccess e) {
            c.json(403, GoJson.error("You don't have permission to create projects in this organization"));
            return;
        } catch (ProjectHooks.LimitExceededException e) {
            c.json(422, GoJson.error(e.getMessage()));
            return;
        }
        projectCache.addProject(project);
        ProjectView view = instanceUrl.apply(c, List.of(ProjectView.of(project, "", role[0]))).getFirst();
        c.json(201, view);
    }

    static final class NoAccess extends RuntimeException {
        NoAccess() {
            super("no create access in target organization");
        }
    }

    public void updateProject(Ctx c) {
        UpdateProjectRequest request;
        try {
            request = c.bindJson(UpdateProjectRequest.class);
        } catch (Binder.BindException e) {
            Bodies.rejectBindError(c, e, e.getMessage());
            return;
        }
        int nameLen = request.name().codePointCount(0, request.name().length());
        if (nameLen < 1 || nameLen > 100) {
            c.json(422, GoJson.error("Project name must be between 1 and 100 characters"));
            return;
        }
        if (!ProjectValidation.NAME.matcher(request.name()).matches()) {
            c.json(422, GoJson.error("Project name can only contain letters, numbers, spaces, hyphens, and underscores"));
            return;
        }
        if (!ProjectValidation.VALID_FRAMEWORKS.contains(request.framework())) {
            c.json(422, GoJson.error(ProjectValidation.INVALID_FRAMEWORK));
            return;
        }
        List<String> healthcheckPaths;
        List<String> labels;
        List<String> terms;
        List<String> languages;
        try {
            healthcheckPaths = request.healthcheckPaths() == null ? null : cleanHealthcheckPaths(request.healthcheckPaths());
            labels = request.profileLabelAllowlist() == null ? null : cleanProfileLabels(request.profileLabelAllowlist());
            terms = request.aiFlaggedTerms() == null ? null : cleanFlaggedTerms(request.aiFlaggedTerms());
            languages = request.aiFlaggedLanguages() == null ? null : cleanLanguages(request.aiFlaggedLanguages());
        } catch (Unprocessable e) {
            c.json(422, GoJson.error(e.getMessage()));
            return;
        }
        UUID projectId = AuthContext.projectId(c);
        Project project = db.transaction(tx -> projectRepository.update(tx, projectId, request.name(), request.framework(),
                request.dropHealthyHealthchecks(), healthcheckPaths, labels, terms, languages));
        projectCache.updateProject(project);
        c.json(200, instanceUrl.apply(c, List.of(project.view(""))).getFirst());
    }

    static List<String> cleanHealthcheckPaths(List<String> in) throws Unprocessable {
        if (in.size() > 50) {
            throw new Unprocessable("At most 50 healthcheck paths are allowed");
        }
        List<String> out = new ArrayList<>();
        for (String raw : in) {
            String path = raw.strip();
            if (path.isEmpty()) {
                continue;
            }
            if (path.codePointCount(0, path.length()) > 200) {
                throw new Unprocessable("Healthcheck paths must be at most 200 characters");
            }
            String base = path.startsWith("*") ? path.substring(1) : path;
            if (base.endsWith("*")) {
                base = base.substring(0, base.length() - 1);
            }
            if (!base.startsWith("/")) {
                throw new Unprocessable("Healthcheck paths must start with / (a leading or trailing * is allowed as a wildcard)");
            }
            if (base.contains("*")) {
                throw new Unprocessable("Wildcards are only allowed as a single leading or trailing *");
            }
            if (base.equals("/") && !base.equals(path)) {
                throw new Unprocessable("Wildcard healthcheck paths need at least one character besides /");
            }
            out.add(path);
        }
        return out;
    }

    static List<String> cleanProfileLabels(List<String> in) throws Unprocessable {
        if (in.size() > 20) {
            throw new Unprocessable("At most 20 profile label keys are allowed");
        }
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (String raw : in) {
            String key = raw.strip();
            if (key.isEmpty() || key.equalsIgnoreCase(LABEL_ENDPOINT)) {
                continue;
            }
            if (key.codePointCount(0, key.length()) > 100) {
                throw new Unprocessable("Profile label keys must be at most 100 characters");
            }
            if (!ProjectValidation.PROFILE_LABEL_KEY.matcher(key).matches()) {
                throw new Unprocessable("Profile label keys may only contain letters, numbers, and . _ : -");
            }
            out.add(key);
        }
        return new ArrayList<>(out);
    }

    static List<String> cleanFlaggedTerms(List<String> in) throws Unprocessable {
        if (in.size() > 200) {
            throw new Unprocessable("At most 200 flagged terms are allowed");
        }
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (String raw : in) {
            String term = raw.strip().toLowerCase();
            if (term.isEmpty()) {
                continue;
            }
            if (term.codePointCount(0, term.length()) > 100) {
                throw new Unprocessable("Flagged terms must be at most 100 characters");
            }
            out.add(term);
        }
        return new ArrayList<>(out);
    }

    static List<String> cleanLanguages(List<String> in) throws Unprocessable {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (String raw : in) {
            String lang = raw.strip().toLowerCase();
            if (lang.isEmpty()) {
                continue;
            }
            if (!LANGUAGES.contains(lang)) {
                throw new Unprocessable("Unknown flagged-term language pack: " + lang);
            }
            out.add(lang);
        }
        return new ArrayList<>(out);
    }

    public void deleteProject(Ctx c) {
        DeleteProjectRequest request;
        try {
            request = c.bindJson(DeleteProjectRequest.class);
        } catch (Binder.BindException e) {
            Bodies.rejectBindError(c, e, e.getMessage());
            return;
        }
        UUID projectId = AuthContext.projectId(c);
        boolean matched = db.transaction(tx -> {
            Project p = projectRepository.findById(tx, projectId)
                    .orElseThrow(() -> new IllegalStateException("project not found: " + projectId));
            if (!p.name().equals(request.name())) {
                return false;
            }
            try {
                projectHooks.runBeforeDelete(tx, projectId);
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            projectRepository.delete(tx, projectId);
            return true;
        });
        if (!matched) {
            c.json(422, GoJson.error("Project name does not match"));
            return;
        }
        projectCache.removeProject(projectId);
        c.json(200, GoJson.h());
    }

    public void generateSourceMapToken(Ctx c) {
        UUID projectId = AuthContext.projectId(c);
        String token = db.transaction(tx -> projectRepository.generateSourceMapToken(tx, projectId));
        projectCache.updateSourceMapToken(projectId, token);
        c.json(200, GoJson.h("sourceMapToken", token));
    }

    // ---- batch ---------------------------------------------------------------------------------------------

    public void batchCreateProjects(Ctx c) throws Exception {
        BatchCreateProjectsRequest request;
        try {
            request = c.bindJson(BatchCreateProjectsRequest.class);
        } catch (Binder.BindException e) {
            Bodies.rejectBindError(c, e, "Invalid request body");
            return;
        }
        Handle tx = Db.tx(c);
        if (!requireOrgWrite(c, tx, request.organizationId())) {
            return;
        }
        try {
            List<ProjectBatch.Result> results = projectBatch.create(tx, request.organizationId(), AuthContext.userId(c), request
                    .projects());
            projectBatch.cacheOnCommit(c, results);
            c.json(201, GoJson.h("projects", projectBatch.response(c, results)));
        } catch (ProjectBatch.RejectedException e) {
            c.json(422, GoJson.error(e.getMessage()));
        }
    }

    /** {@code requireOrgWrite} (dashboards.controller.go): a member above readonly of the organization; false when it answered. */
    public boolean requireOrgWrite(Ctx c, Handle tx, int organizationId) {
        String role = organizationRepository.getUserRole(tx, organizationId, AuthContext.userId(c));
        if (role.isEmpty()) {
            c.json(404, GoJson.error("Organization not found"));
            return false;
        }
        if (role.equals("readonly")) {
            c.json(403, GoJson.error("You have read-only access to this organization"));
            return false;
        }
        return true;
    }
}
