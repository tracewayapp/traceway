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
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.jdbi.v3.core.Handle;

/** The template gallery and the default dashboards of a project that has none. */
final class TemplateController {
    private TemplateController() {}

    record InstallTemplateRequest(Integer organizationId, List<UUID> projectIds) {}

    private record TemplateItem(String key, String name, String description, String category, int widgetCount) {}

    static void list(Ctx c) {
        String search = GoStrings.trimSpace(c.query("search")).toLowerCase(Locale.ROOT);
        String category = GoStrings.trimSpace(c.query("category"));
        List<TemplateItem> items = Failed.to("list dashboard templates", () -> DashboardTemplateRepository.get().findAll(Db.tx(c))).stream()
                .filter(t -> category.isEmpty() || t.category().equals(category))
                .filter(t -> (t.key() + " " + t.name() + " " + t.description() + " " + t.category())
                        .toLowerCase(Locale.ROOT).contains(search))
                .map(t -> new TemplateItem(t.key(), t.name(), t.description(), t.category(),
                        DashboardController.widgetCount(t.definition(), "dashboard template " + t.key())))
                .toList();
        c.json(200, GoJson.h("templates", items));
    }

    static void install(Ctx c) throws InvalidTemplateException {
        InstallTemplateRequest req = Bodies.bind(c, InstallTemplateRequest.class, "Invalid request body");
        if (req == null) {
            return;
        }
        Handle tx = Db.tx(c);
        DashboardTemplate template = Failed.to("find dashboard template",
                        () -> DashboardTemplateRepository.get().findByKey(tx, c.param("key")))
                .orElseThrow(() -> HttpException.notFound("Template not found"));
        int organizationId = DashboardAccess.targetOrganization(c, req.organizationId);
        DashboardAccess.requireOrganizationWrite(c, organizationId);
        Dashboard dashboard = TemplateInstaller.install(tx, template, organizationId, DashboardAccess.createdBy(c), "");
        DashboardAccess.applyToProjects(c, dashboard, DashboardAccess.targetProjects(c, req.projectIds));
        c.json(201, ListItem.of(dashboard));
    }

    static void populateDefaults(Ctx c) throws InvalidTemplateException {
        Handle tx = Db.tx(c);
        UUID projectId = AuthContext.projectId(c);
        if (!Failed.to("list dashboard assignments", () -> DashboardRepository.get().findAssignmentsByProject(tx, projectId))
                .isEmpty()) {
            throw HttpException.invalid("Project already has dashboards.");
        }
        Project project = Failed.to("find project", () -> ProjectRepository.get().findById(tx, projectId)).orElse(null);
        if (project == null || project.organizationId() == null) {
            throw HttpException.invalid("Project has no organization.");
        }
        DashboardAccess.requireOrganizationWrite(c, project.organizationId());
        String key = TemplateInstaller.defaultTemplate(project.framework());
        if (key == null) {
            throw HttpException.invalid("No default dashboards are available for this project's framework.");
        }
        List<ListItem> items = new ArrayList<>();
        DashboardTemplate template = Failed.to("find dashboard template " + key,
                () -> DashboardTemplateRepository.get().findByKey(tx, key)).orElse(null);
        if (template == null) {
            TemplateInstaller.reportUnseeded(key);
        } else {
            Dashboard dashboard = TemplateInstaller.install(tx, template, project.organizationId(),
                    DashboardAccess.createdBy(c), project.name());
            Failed.to("assign default dashboard", () -> DashboardRepository.get().assign(tx, projectId, dashboard.id(), 0));
            items.add(ListItem.of(dashboard));
        }
        c.json(201, GoJson.h("dashboards", items));
    }
}
