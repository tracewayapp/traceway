package com.tracewayapp.traceway.services.dashboards;

import com.tracewayapp.traceway.dto.dashboards.TemplateInstallRequest;
import com.tracewayapp.traceway.dto.dashboards.TemplateSummary;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.dashboards.Dashboard;
import com.tracewayapp.traceway.models.dashboards.DashboardTemplate;
import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.repositories.transactional.DashboardRepository;
import com.tracewayapp.traceway.repositories.transactional.DashboardTemplateRepository;
import com.tracewayapp.traceway.repositories.transactional.ProjectRepository;
import com.tracewayapp.traceway.util.Strings;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** The template gallery, and the default dashboards of a project that has none. */
@Service
public class TemplateService {
    private final DashboardTemplateRepository dashboardTemplateRepository;
    private final DashboardRepository dashboardRepository;
    private final ProjectRepository projectRepository;
    private final DashboardAccess dashboardAccess;
    private final DashboardPlacement dashboardPlacement;
    private final TemplateInstaller templateInstaller;

    TemplateService(DashboardTemplateRepository dashboardTemplateRepository, DashboardRepository dashboardRepository,
            ProjectRepository projectRepository, DashboardAccess dashboardAccess, DashboardPlacement dashboardPlacement,
            TemplateInstaller templateInstaller) {
        this.dashboardTemplateRepository = dashboardTemplateRepository;
        this.dashboardRepository = dashboardRepository;
        this.projectRepository = projectRepository;
        this.dashboardAccess = dashboardAccess;
        this.dashboardPlacement = dashboardPlacement;
        this.templateInstaller = templateInstaller;
    }

    /** The templates of a category (of all for {@code ""}) that contain the search in any of their texts. */
    public List<TemplateSummary> search(String search, String category) {
        String text = Strings.trimSpace(search).toLowerCase(Locale.ROOT);
        String wanted = Strings.trimSpace(category);
        return dashboardTemplateRepository.findAll().stream()
                .filter(template -> wanted.isEmpty() || template.category().equals(wanted))
                .filter(template -> String.join(" ", template.key(), template.name(), template.description(), template.category())
                        .toLowerCase(Locale.ROOT).contains(text))
                .map(template -> TemplateSummary.of(template,
                        Definitions.countWidgets(template.definition(), "dashboard template " + template.key())))
                .toList();
    }

    /** @param openProject the project the user has open, null when the page did not say */
    @Transactional
    public Dashboard install(int userId, @Nullable UUID openProject, String key, TemplateInstallRequest request) {
        DashboardTemplate template = dashboardTemplateRepository.findByKey(key)
                .orElseThrow(() -> ApiException.notFound("Template not found"));
        int organizationId = dashboardPlacement.organization(userId, request.organizationId(), openProject);
        Dashboard dashboard = templateInstaller.install(template, organizationId, userId, "");
        dashboardPlacement.show(userId, dashboard, DashboardPlacement.projects(request.projectIds(), openProject));
        return dashboard;
    }

    /** Installs the defaults of a project without dashboards. None, when the template of its framework is not seeded. */
    @Transactional
    public List<Dashboard> populateDefaults(int userId, UUID projectId) {
        if (!dashboardRepository.findAssignmentsByProject(projectId).isEmpty()) {
            throw ApiException.invalid("Project already has dashboards.");
        }
        Project project = projectRepository.findById(projectId).filter(found -> found.organizationId() != null)
                .orElseThrow(() -> ApiException.invalid("Project has no organization."));
        dashboardAccess.requireOrganizationWrite(userId, project.organizationId());
        if (TemplateInstaller.defaultTemplate(project.framework()) == null) {
            throw ApiException.invalid("No default dashboards are available for this project's framework.");
        }
        return templateInstaller.installDefault(project, userId).stream().toList();
    }
}
