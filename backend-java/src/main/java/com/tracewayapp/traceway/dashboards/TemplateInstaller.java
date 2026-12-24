package com.tracewayapp.traceway.dashboards;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.dashboards.DashboardModels.Dashboard;
import com.tracewayapp.traceway.dashboards.DashboardModels.DashboardTemplate;
import com.tracewayapp.traceway.dashboards.DashboardModels.ProjectDashboard;
import com.tracewayapp.traceway.dashboards.DashboardModels.Widget;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Failed;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.projects.Project;
import java.io.IOException;
import java.util.List;
import org.jdbi.v3.core.Handle;

/** Copies marketplace templates into an organization, and the default one of a framework into a new project. */
public final class TemplateInstaller {
    private TemplateInstaller() {}

    static final String BROWSER_TEMPLATE = "browser-performance";
    static final String OTEL_AGENT_TEMPLATE = "traceway-otel-agent";

    static final class InvalidTemplateException extends Exception {
        InvalidTemplateException(String message, Throwable cause) {
            super(message + " (invalid dashboard template)", cause);
        }
    }

    /** The template a project of this framework starts with, null when it has none. */
    static String defaultTemplate(String framework) {
        return switch (framework) {
            case "opentelemetry" -> OTEL_AGENT_TEMPLATE;
            case "gin", "fiber", "chi", "fasthttp", "stdlib", "custom" -> "golang";
            case "react", "svelte", "vuejs", "jquery" -> BROWSER_TEMPLATE;
            // Flutter and React Native measure other things than the native SDKs, so each has its own.
            case "flutter" -> "flutter-performance";
            case "react-native" -> "react-native-performance";
            case "ios", "android" -> "mobile-performance";
            default -> null;
        };
    }

    /**
     * The copy is named after {@code projectName} when the template's name is taken in the organization; without one (a
     * gallery install for any number of projects) it is numbered.
     */
    static Dashboard install(Handle tx, DashboardTemplate template, int organizationId, Integer createdBy,
                             String projectName) throws InvalidTemplateException {
        List<Widget> widgets = Definitions.withIds(widgets(template));
        List<Dashboard> existing = Failed.to("list dashboards",
                () -> DashboardRepository.get().findByOrganization(tx, organizationId));
        String name = Definitions.uniqueName(n -> DashboardAccess.nameTaken(existing, n), template.name(), projectName,
                Definitions.MAX_NAME_LENGTH);
        return DashboardAccess.create("install template " + template.key(), tx, Dashboard.draft(organizationId, name, template.description(),
                Definitions.write(widgets), template.key(), createdBy), DashboardAccess.NAME_TAKEN);
    }

    private static List<Widget> widgets(DashboardTemplate template) throws InvalidTemplateException {
        List<Widget> widgets;
        try {
            widgets = Definitions.parse(template.definition()).widgets();
        } catch (IOException e) {
            throw new InvalidTemplateException(
                    "failed to parse template " + template.key() + " definition: " + e.getMessage(), e);
        }
        widgets = widgets.stream()
                .map(w -> new Widget(w.id(), w.title(), Definitions.typeOrDefault(w.widgetType()), w.config())).toList();
        for (Widget w : widgets) {
            if (!Definitions.isWidgetType(w.widgetType())) {
                throw new InvalidTemplateException(
                        "template " + template.key() + " contains unsupported widget type " + w.widgetType(), null);
            }
        }
        return widgets;
    }

    /**
     * Dashboard names are unique per organization: the lock keeps two projects created at the same moment from picking
     * the same free name and failing the second creation.
     */
    private static void lockNames(Handle tx, int organizationId) {
        if (!Db.isSqlite()) {
            tx.execute("SELECT pg_advisory_xact_lock(824738, ?)", organizationId);
        }
    }

    /** Gives a browser project its Web Performance dashboard, whichever way the project was created. */
    public static void ensureBrowserDefault(Handle tx, Project project) throws InvalidTemplateException {
        if (BROWSER_TEMPLATE.equals(defaultTemplate(project.framework()))) {
            ensureDefault(tx, project, BROWSER_TEMPLATE);
        }
    }

    /** The same for a mobile project too: {@code Seed} creates projects without a person. */
    public static void ensureClientDefault(Handle tx, Project project) {
        try {
            switch (project.framework()) {
                case "flutter", "react-native", "android", "ios" -> ensureDefault(tx, project, defaultTemplate(project.framework()));
                default -> ensureBrowserDefault(tx, project);
            }
        } catch (InvalidTemplateException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void ensureDefault(Handle tx, Project project, String key) throws InvalidTemplateException {
        if (project.organizationId() == null) {
            return;
        }
        lockNames(tx, project.organizationId());
        DashboardRepository dashboards = DashboardRepository.get();
        if (dashboards.findByProject(tx, project.id()).stream().anyMatch(d -> key.equals(d.templateKey()))) {
            return;
        }
        DashboardTemplate template = DashboardTemplateRepository.get().findByKey(tx, key)
                .orElseThrow(() -> new IllegalStateException(key + " dashboard template is not seeded"));
        Dashboard dashboard = install(tx, template, project.organizationId(), null, project.name());
        int next = dashboards.findAssignmentsByProject(tx, project.id()).stream()
                .mapToInt(ProjectDashboard::position).max().orElse(-1) + 1;
        dashboards.assign(tx, project.id(), dashboard.id(), next);
    }

    /** Installs the defaults of a project a person creates; a broken or missing template is only reported. */
    static void populateDefaults(Handle tx, Project project, Integer createdBy) {
        String key = defaultTemplate(project.framework());
        if (project.organizationId() == null || key == null) {
            return;
        }
        lockNames(tx, project.organizationId());
        if (!DashboardRepository.get().findAssignmentsByProject(tx, project.id()).isEmpty()) {
            return;
        }
        DashboardTemplate template = DashboardTemplateRepository.get().findByKey(tx, key).orElse(null);
        if (template == null) {
            reportUnseeded(key);
            return;
        }
        try {
            Dashboard dashboard = install(tx, template, project.organizationId(), createdBy, project.name());
            DashboardRepository.get().assign(tx, project.id(), dashboard.id(), 0);
        } catch (InvalidTemplateException e) {
            Log.localError("default dashboards of project " + project.id(), e);
            Monitoring.captureException(e);
        }
    }

    static void reportUnseeded(String key) {
        Log.error("default dashboard template " + key + " is not seeded", null);
    }
}
