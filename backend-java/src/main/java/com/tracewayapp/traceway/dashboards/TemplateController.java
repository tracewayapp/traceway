package com.tracewayapp.traceway.dashboards;

import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.dashboards.DashboardModels.Dashboard;
import com.tracewayapp.traceway.dashboards.DashboardModels.DashboardTemplate;
import com.tracewayapp.traceway.dashboards.DashboardModels.ListItem;
import com.tracewayapp.traceway.dashboards.TemplateInstaller.InvalidTemplateException;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.Failed;
import com.tracewayapp.traceway.http.HttpException;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.middleware.Bodies;
import com.tracewayapp.traceway.projects.Project;
import com.tracewayapp.traceway.projects.ProjectRepository;
import com.tracewayapp.traceway.util.GoStrings;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.jdbi.v3.core.Handle;

/** The template gallery and the default dashboards of a project that has none. */
@Singleton
final class TemplateController {
    private final DashboardTemplateRepository dashboardTemplateRepository;
    private final DashboardAccess dashboardAccess;
    private final DashboardRepository dashboardRepository;
    private final ProjectRepository projectRepository;
    private final TemplateInstaller templateInstaller;

    @Inject
    TemplateController(DashboardTemplateRepository dashboardTemplateRepository, DashboardAccess dashboardAccess,
            DashboardRepository dashboardRepository, ProjectRepository projectRepository, TemplateInstaller templateInstaller) {
        this.dashboardTemplateRepository = dashboardTemplateRepository;
        this.dashboardAccess = dashboardAccess;
        this.dashboardRepository = dashboardRepository;
        this.projectRepository = projectRepository;
        this.templateInstaller = templateInstaller;
    }

    record InstallTemplateRequest(Integer organizationId, List<UUID> projectIds) {}

    private record TemplateItem(String key, String name, String description, String category, int widgetCount) {}

    void list(Ctx c) {
        String search = GoStrings.trimSpace(c.query("search")).toLowerCase(Locale.ROOT);
        String category = GoStrings.trimSpace(c.query("category"));
        List<TemplateItem> items = Failed.to("list dashboard templates", () -> dashboardTemplateRepository.findAll(Db.tx(c)))
                .stream()
                .filter(t -> category.isEmpty() || t.category().equals(category))
                .filter(t -> (t.key() + " " + t.name() + " " + t.description() + " " + t.category())
                        .toLowerCase(Locale.ROOT).contains(search))
                .map(t -> new TemplateItem(t.key(), t.name(), t.description(), t.category(),
                        DashboardController.widgetCount(t.definition(), "dashboard template " + t.key())))
                .toList();
        c.json(200, GoJson.h("templates", items));
    }

    void install(Ctx c) throws InvalidTemplateException {
        InstallTemplateRequest req = Bodies.bind(c, InstallTemplateRequest.class, "Invalid request body");
        if (req == null) {
            return;
        }
        Handle tx = Db.tx(c);
        DashboardTemplate template = Failed.to("find dashboard template",
                        () -> dashboardTemplateRepository.findByKey(tx, c.param("key")))
                .orElseThrow(() -> HttpException.notFound("Template not found"));
        int organizationId = dashboardAccess.targetOrganization(c, req.organizationId);
        dashboardAccess.requireOrganizationWrite(c, organizationId);
        Dashboard dashboard = templateInstaller.install(tx, template, organizationId, DashboardAccess.createdBy(c), "");
        dashboardAccess.applyToProjects(c, dashboard, DashboardAccess.targetProjects(c, req.projectIds));
        c.json(201, ListItem.of(dashboard));
    }

    void populateDefaults(Ctx c) throws InvalidTemplateException {
        Handle tx = Db.tx(c);
        UUID projectId = AuthContext.projectId(c);
        if (!Failed.to("list dashboard assignments", () -> dashboardRepository.findAssignmentsByProject(tx, projectId))
                .isEmpty()) {
            throw HttpException.invalid("Project already has dashboards.");
        }
        Project project = Failed.to("find project", () -> projectRepository.findById(tx, projectId)).orElse(null);
        if (project == null || project.organizationId() == null) {
            throw HttpException.invalid("Project has no organization.");
        }
        dashboardAccess.requireOrganizationWrite(c, project.organizationId());
        String key = TemplateInstaller.defaultTemplate(project.framework());
        if (key == null) {
            throw HttpException.invalid("No default dashboards are available for this project's framework.");
        }
        List<ListItem> items = new ArrayList<>();
        DashboardTemplate template = Failed.to("find dashboard template " + key,
                () -> dashboardTemplateRepository.findByKey(tx, key)).orElse(null);
        if (template == null) {
            TemplateInstaller.reportUnseeded(key);
        } else {
            Dashboard dashboard = templateInstaller.install(tx, template, project.organizationId(),
                    DashboardAccess.createdBy(c), project.name());
            Failed.to("assign default dashboard", () -> dashboardRepository.assign(tx, projectId, dashboard.id(), 0));
            items.add(ListItem.of(dashboard));
        }
        c.json(201, GoJson.h("dashboards", items));
    }
}
