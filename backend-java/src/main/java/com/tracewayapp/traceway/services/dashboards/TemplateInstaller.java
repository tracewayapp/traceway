package com.tracewayapp.traceway.services.dashboards;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.models.dashboards.Dashboard;
import com.tracewayapp.traceway.models.dashboards.DashboardTemplate;
import com.tracewayapp.traceway.models.dashboards.Widget;
import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.repositories.transactional.DashboardRepository;
import com.tracewayapp.traceway.repositories.transactional.DashboardTemplateRepository;
import java.io.IOException;
import java.util.List;
import java.util.Optional;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;

/**
 * Copies templates into an organization, and the default one of a framework into a new project. Its callers hold the
 * transaction, which is the one the project is created in.
 */
@Service
public class TemplateInstaller {
    static final String BROWSER_TEMPLATE = "browser-performance";
    static final String OTEL_AGENT_TEMPLATE = "traceway-otel-agent";

    private final DashboardRepository dashboardRepository;
    private final DashboardTemplateRepository dashboardTemplateRepository;
    private final DashboardWriter dashboardWriter;

    TemplateInstaller(DashboardRepository dashboardRepository, DashboardTemplateRepository dashboardTemplateRepository,
            DashboardWriter dashboardWriter) {
        this.dashboardRepository = dashboardRepository;
        this.dashboardTemplateRepository = dashboardTemplateRepository;
        this.dashboardWriter = dashboardWriter;
    }

    /** A template of the gallery that is no dashboard. */
    public static final class InvalidTemplateException extends RuntimeException {
        InvalidTemplateException(String key, String problem, @Nullable Throwable cause) {
            super("dashboard template " + key + ": " + problem, cause);
        }
    }

    /** The template a project of this framework starts with, null when it has none. */
    static @Nullable String defaultTemplate(String framework) {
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
    Dashboard install(DashboardTemplate template, int organizationId, @Nullable Integer createdBy, String projectName) {
        List<Widget> widgets = Definitions.withIds(widgets(template));
        List<Dashboard> existing = dashboardRepository.findByOrganization(organizationId);
        String name = DashboardNames.forProject(wanted -> DashboardNames.isTaken(existing, wanted), template.name(), projectName);
        return dashboardWriter.insert(Dashboard.draft(organizationId, name, template.description(), Definitions.write(widgets),
                template.key(), createdBy), DashboardNames.TAKEN);
    }

    private static List<Widget> widgets(DashboardTemplate template) {
        List<Widget> widgets;
        try {
            widgets = Definitions.parse(template.definition()).widgets().stream()
                    .map(widget -> new Widget(widget.id(), widget.title(), Definitions.typeOrDefault(widget.widgetType()),
                            widget.config()))
                    .toList();
        } catch (IOException e) {
            throw new InvalidTemplateException(template.key(), e.getMessage(), e);
        }
        for (Widget widget : widgets) {
            if (!Definitions.isWidgetType(widget.widgetType())) {
                throw new InvalidTemplateException(template.key(), "unsupported widget type " + widget.widgetType(), null);
            }
        }
        return widgets;
    }

    /** Gives a browser project its Web Performance dashboard, whichever way the project was created. */
    public void ensureBrowserDefault(Project project) {
        if (BROWSER_TEMPLATE.equals(defaultTemplate(project.framework()))) {
            ensureDefault(project, BROWSER_TEMPLATE);
        }
    }

    /** As {@link #ensureBrowserDefault}, and the same for a mobile project: for projects no person creates. */
    public void ensureClientDefault(Project project) {
        switch (project.framework()) {
            case "flutter", "react-native", "android", "ios" -> ensureDefault(project, defaultTemplate(project.framework()));
            default -> ensureBrowserDefault(project);
        }
    }

    private void ensureDefault(Project project, String key) {
        if (project.organizationId() == null) {
            return;
        }
        dashboardRepository.lockNames(project.organizationId());
        if (dashboardRepository.findByProject(project.id()).stream().anyMatch(shown -> key.equals(shown.templateKey()))) {
            return;
        }
        DashboardTemplate template = dashboardTemplateRepository.findByKey(key)
                .orElseThrow(() -> new IllegalStateException("dashboard template " + key + " is not seeded"));
        Dashboard dashboard = install(template, project.organizationId(), null, project.name());
        dashboardRepository.assign(project.id(), dashboard.id(),
                DashboardPlacement.nextPosition(dashboardRepository.findAssignmentsByProject(project.id())));
    }

    /** Installs the defaults of a project a person creates; a broken or missing template is only reported. */
    public void populateDefaults(Project project, Integer createdBy) {
        if (project.organizationId() == null || defaultTemplate(project.framework()) == null) {
            return;
        }
        dashboardRepository.lockNames(project.organizationId());
        if (!dashboardRepository.findAssignmentsByProject(project.id()).isEmpty()) {
            return;
        }
        try {
            installDefault(project, createdBy);
        } catch (InvalidTemplateException e) {
            Log.localError("default dashboards of project " + project.id(), e);
            Monitoring.captureException(e);
        }
    }

    /** Installs the template of the framework as the first tab. Without it in the gallery there is a line in the log. */
    Optional<Dashboard> installDefault(Project project, Integer createdBy) {
        String key = defaultTemplate(project.framework());
        Optional<Dashboard> installed = dashboardTemplateRepository.findByKey(key)
                .map(template -> install(template, project.organizationId(), createdBy, project.name()));
        installed.ifPresentOrElse(dashboard -> dashboardRepository.assign(project.id(), dashboard.id(), 0),
                () -> Log.error("default dashboard template " + key + " is not seeded", null));
        return installed;
    }
}
