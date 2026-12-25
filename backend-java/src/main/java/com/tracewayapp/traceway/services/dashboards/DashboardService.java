package com.tracewayapp.traceway.services.dashboards;

import com.tracewayapp.traceway.dto.dashboards.DashboardApplyRequest;
import com.tracewayapp.traceway.dto.dashboards.DashboardCopyRequest;
import com.tracewayapp.traceway.dto.dashboards.DashboardCreateRequest;
import com.tracewayapp.traceway.dto.dashboards.DashboardLibraryResponse;
import com.tracewayapp.traceway.dto.dashboards.DashboardListResponse;
import com.tracewayapp.traceway.dto.dashboards.DashboardResponse;
import com.tracewayapp.traceway.dto.dashboards.DashboardSummaryResponse;
import com.tracewayapp.traceway.dto.dashboards.DashboardUpdateRequest;
import com.tracewayapp.traceway.dto.dashboards.LibraryDashboard;
import com.tracewayapp.traceway.dto.dashboards.LibraryOrganization;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.accounts.UserOrganization;
import com.tracewayapp.traceway.models.dashboards.Dashboard;
import com.tracewayapp.traceway.models.dashboards.DashboardAssignment;
import com.tracewayapp.traceway.models.dashboards.ProjectDashboard;
import com.tracewayapp.traceway.models.dashboards.StarredWidget;
import com.tracewayapp.traceway.models.dashboards.Widget;
import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.repositories.transactional.DashboardRepository;
import com.tracewayapp.traceway.repositories.transactional.OrganizationRepository;
import com.tracewayapp.traceway.repositories.transactional.ProjectRepository;
import com.tracewayapp.traceway.services.dashboards.Definitions.InvalidWidgetException;
import com.tracewayapp.traceway.services.dashboards.Definitions.UnsupportedVersionException;
import com.tracewayapp.traceway.util.Strings;
import com.tracewayapp.traceway.util.TextFormat;
import java.io.IOException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Dashboards as a whole and the projects that show them; {@link WidgetService} changes what is on one. The project a user has
 * open is null when the page did not say.
 */
@Service
public class DashboardService {
    private static final String STALE = "The dashboard list is out of date. Please refresh and try again.";
    private static final String COPY_SUFFIX = " (copy)";

    private final DashboardRepository dashboardRepository;
    private final ProjectRepository projectRepository;
    private final OrganizationRepository organizationRepository;
    private final DashboardAccess dashboardAccess;
    private final DashboardPlacement dashboardPlacement;
    private final DashboardWriter dashboardWriter;

    DashboardService(DashboardRepository dashboardRepository, ProjectRepository projectRepository,
            OrganizationRepository organizationRepository, DashboardAccess dashboardAccess,
            DashboardPlacement dashboardPlacement, DashboardWriter dashboardWriter) {
        this.dashboardRepository = dashboardRepository;
        this.projectRepository = projectRepository;
        this.organizationRepository = organizationRepository;
        this.dashboardAccess = dashboardAccess;
        this.dashboardPlacement = dashboardPlacement;
        this.dashboardWriter = dashboardWriter;
    }

    public DashboardListResponse list(UUID projectId) {
        List<DashboardSummaryResponse> dashboards = dashboardRepository.findByProject(projectId).stream()
                .map(DashboardSummaryResponse::of).toList();
        String framework = projectRepository.findById(projectId).map(Project::framework).orElse("");
        boolean canPopulateDefaults = dashboards.isEmpty() && TemplateInstaller.defaultTemplate(framework) != null;
        return new DashboardListResponse(canPopulateDefaults, dashboards, framework);
    }

    /** Every dashboard of the organizations the user is in. */
    @Transactional
    public DashboardLibraryResponse library(int userId) {
        return new DashboardLibraryResponse(organizationRepository.findByUserIdWithRoles(userId).stream()
                .map(this::library).toList());
    }

    private LibraryOrganization library(UserOrganization organization) {
        Map<Integer, List<UUID>> projects = dashboardRepository.findAssignmentsByOrganization(organization.id()).stream()
                .collect(Collectors.groupingBy(DashboardAssignment::dashboardId,
                        Collectors.mapping(DashboardAssignment::projectId, Collectors.toList())));
        List<LibraryDashboard> dashboards = dashboardRepository.findByOrganization(organization.id()).stream()
                .map(dashboard -> LibraryDashboard.of(dashboard,
                        Definitions.countWidgets(dashboard.definition(), "dashboard " + dashboard.id()),
                        projects.getOrDefault(dashboard.id(), List.of())))
                .toList();
        return new LibraryOrganization(organization.id(), organization.name(), organization.role(), dashboards);
    }

    @Transactional
    public DashboardResponse get(int userId, int id, @Nullable UUID openProject) {
        Dashboard dashboard = dashboardAccess.readable(userId, id);
        List<Widget> widgets = Definitions.stored(dashboard).widgets();
        Set<String> starred = openProject == null ? Set.of() : dashboardRepository.findStarred(openProject, id).stream()
                .map(StarredWidget::widgetId).collect(Collectors.toSet());
        List<UUID> projects = dashboardRepository.findAssignmentsByDashboard(id).stream()
                .map(ProjectDashboard::projectId).toList();
        return DashboardResponse.of(dashboard, projects, widgets, starred);
    }

    @Transactional
    public Dashboard create(int userId, @Nullable UUID openProject, DashboardCreateRequest request) {
        int organizationId = dashboardPlacement.organization(userId, request.organizationId(), openProject);
        String name = DashboardNames.valid(request.name());
        requireFree(organizationId, name);
        List<Widget> widgets = widgets(request.definition());
        Dashboard dashboard = dashboardWriter.insert(Dashboard.draft(organizationId, name, request.description(),
                Definitions.write(widgets), null, userId), DashboardNames.TAKEN);
        dashboardPlacement.show(userId, dashboard,
                DashboardPlacement.projects(request.applyToProjectIds(), openProject));
        return dashboard;
    }

    private void requireFree(int organizationId, String name) {
        if (DashboardNames.isTaken(dashboardRepository.findByOrganization(organizationId), name)) {
            throw ApiException.invalid(DashboardNames.TAKEN);
        }
    }

    /** The widgets of a document a client sent. */
    private static List<Widget> widgets(@Nullable RawJson definition) {
        try {
            return Definitions.withIds(Definitions.checked(Definitions.parse(definition).widgets()));
        } catch (UnsupportedVersionException e) {
            throw ApiException.invalid(Definitions.VERSION_PROBLEM);
        } catch (IOException e) {
            throw ApiException.invalid("Invalid dashboard definition JSON.");
        } catch (InvalidWidgetException e) {
            throw ApiException.invalid(e.getMessage());
        }
    }

    @Transactional
    public Dashboard update(int userId, int id, DashboardUpdateRequest request) {
        Dashboard dashboard = dashboardAccess.writable(userId, id);
        String name = request.name() == null ? dashboard.name() : DashboardNames.valid(request.name());
        if (!name.equalsIgnoreCase(dashboard.name())) {
            requireFree(dashboard.organizationId(), name);
        }
        String description = request.description() == null ? dashboard.description() : request.description();
        RawJson definition = dashboard.definition();
        if (request.definition() != null) {
            List<Widget> widgets = widgets(request.definition());
            dashboardWriter.removeStarsOfLost(dashboard, widgets);
            definition = Definitions.write(widgets);
        }
        Dashboard edited = dashboard.edited(name, description, definition);
        dashboardWriter.update(edited, DashboardNames.TAKEN);
        return edited;
    }

    /** Deletes a dashboard everywhere. For somebody who cannot see it, it is gone already. */
    @Transactional
    public void delete(int userId, int id) {
        Dashboard dashboard = dashboardRepository.findById(id).orElse(null);
        if (dashboard == null || !dashboardAccess.isMember(userId, dashboard.organizationId())) {
            return;
        }
        dashboardAccess.requireOrganizationWrite(userId, dashboard.organizationId());
        dashboardRepository.unstarDashboardEverywhere(id);
        dashboardRepository.unassignEverywhere(id);
        dashboardRepository.delete(id);
    }

    /** Shows the dashboard in exactly the projects the request names. Only those that change need write access. */
    @Transactional
    public void apply(int userId, int id, DashboardApplyRequest request) {
        Dashboard dashboard = dashboardAccess.writable(userId, id);
        Set<UUID> added = new LinkedHashSet<>(request.projectIds());
        for (ProjectDashboard assignment : dashboardRepository.findAssignmentsByDashboard(id)) {
            if (!added.remove(assignment.projectId())) {
                dashboardPlacement.hide(userId, dashboard, assignment.projectId());
            }
        }
        dashboardPlacement.show(userId, dashboard, added);
    }

    /** @param projectId null for an id that is none, which matters only for a dashboard that exists */
    @Transactional
    public void unapply(int userId, int id, @Nullable UUID projectId) {
        Dashboard dashboard = dashboardAccess.readable(userId, id);
        if (projectId == null) {
            throw ApiException.badRequest("Invalid project id");
        }
        dashboardPlacement.hide(userId, dashboard, projectId);
    }

    @Transactional
    public Dashboard copy(int userId, int id, DashboardCopyRequest request) {
        Dashboard source = dashboardAccess.readable(userId, id);
        int organizationId = request.organizationId() == null ? source.organizationId() : request.organizationId();
        dashboardAccess.requireOrganizationWrite(userId, organizationId);
        String wanted = Strings.trimSpace(request.name());
        String name = DashboardNames.free(dashboardRepository.findByOrganization(organizationId),
                TextFormat.truncateRunes(wanted.isEmpty() ? source.name() : wanted, DashboardNames.MAX_LENGTH), COPY_SUFFIX,
                DashboardNames.TAKEN);
        Dashboard copy = dashboardWriter.insert(Dashboard.draft(organizationId, name, source.description(),
                source.definition(), source.templateKey(), userId), DashboardNames.TAKEN);
        dashboardPlacement.show(userId, copy, DashboardPlacement.projects(request.applyToProjectIds(), null));
        return copy;
    }

    /** Puts the tabs of a project in a new order. */
    @Transactional
    public void reorder(UUID projectId, List<Integer> dashboardIds) {
        Map<Integer, ProjectDashboard> assignments = dashboardRepository.findAssignmentsByProject(projectId).stream()
                .collect(Collectors.toMap(ProjectDashboard::dashboardId, Function.identity()));
        IdOrder.requireComplete(dashboardIds, assignments.keySet(), STALE);
        for (int position = 0; position < dashboardIds.size(); position++) {
            ProjectDashboard assignment = assignments.get(dashboardIds.get(position));
            if (assignment.position() != position) {
                dashboardRepository.moveAssignment(assignment.id(), position);
            }
        }
    }
}
