package com.tracewayapp.traceway.dashboards;

import com.tracewayapp.traceway.accounts.OrganizationRepository;
import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.dashboards.DashboardModels.Dashboard;
import com.tracewayapp.traceway.dashboards.DashboardModels.ProjectDashboard;
import com.tracewayapp.traceway.db.Database;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.Failed;
import com.tracewayapp.traceway.http.HttpException;
import com.tracewayapp.traceway.projects.Project;
import com.tracewayapp.traceway.projects.ProjectRepository;
import com.tracewayapp.traceway.util.GoFormat;
import com.tracewayapp.traceway.util.GoStrings;
import com.tracewayapp.traceway.util.Uuids;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.jdbi.v3.core.Handle;

/**
 * What the caller of a dashboard route may touch. Dashboards belong to an organization, so the organization role decides
 * about the document and the effective project role about where it is shown. Every method refuses by throwing.
 */
@Singleton
final class DashboardAccess {
    static final int MAX_BODY_BYTES = 5 << 20;
    static final String NAME_TAKEN = "A dashboard with this name already exists.";

    private final DashboardRepository dashboardRepository;
    private final OrganizationRepository organizationRepository;
    private final ProjectRepository projectRepository;

    @Inject
    DashboardAccess(DashboardRepository dashboardRepository, OrganizationRepository organizationRepository,
            ProjectRepository projectRepository) {
        this.dashboardRepository = dashboardRepository;
        this.organizationRepository = organizationRepository;
        this.projectRepository = projectRepository;
    }

    Dashboard readable(Ctx c) {
        int id = dashboardId(c);
        Dashboard dashboard = Failed.to("load dashboard", () -> dashboardRepository.findById(Db.tx(c), id)).orElse(null);
        if (dashboard == null || organizationRole(c, dashboard.organizationId()).isEmpty()) {
            throw HttpException.notFound("Dashboard not found");
        }
        return dashboard;
    }

    Dashboard writable(Ctx c) {
        Dashboard dashboard = readable(c);
        refuseReadonly(organizationRole(c, dashboard.organizationId()));
        return dashboard;
    }

    static int dashboardId(Ctx c) {
        Integer id = GoFormat.atoi(c.param("id"));
        if (id == null) {
            throw HttpException.badRequest("Invalid dashboard id");
        }
        return id;
    }

    /** Empty when the caller is not a member. */
    String organizationRole(Ctx c, int organizationId) {
        return Failed.to("resolve organization role",
                () -> organizationRepository.getUserRole(Db.tx(c), organizationId, AuthContext.userId(c)));
    }

    void requireOrganizationWrite(Ctx c, int organizationId) {
        String role = organizationRole(c, organizationId);
        if (role.isEmpty()) {
            throw HttpException.notFound("Organization not found");
        }
        refuseReadonly(role);
    }

    static void refuseReadonly(String role) {
        if (role.equals("readonly")) {
            throw HttpException.forbidden("You have read-only access to this organization");
        }
    }

    void requireProjectWrite(Ctx c, UUID projectId) {
        String role = Failed.to("resolve project role",
                () -> projectRepository.getEffectiveRole(Db.tx(c), projectId, AuthContext.userId(c)));
        if (role.isEmpty() || role.equals("readonly")) {
            throw HttpException.forbidden("You do not have write access to this project");
        }
    }

    /** The organization the body names, else the one of the project in the query. */
    int targetOrganization(Ctx c, Integer explicit) {
        if (explicit != null) {
            return explicit;
        }
        UUID projectId = queryProject(c);
        Project project = projectId == null ? null : project(Db.tx(c), projectId);
        if (project == null || project.organizationId() == null) {
            throw HttpException.invalid("An organization is required.");
        }
        return project.organizationId();
    }

    private Project project(Handle tx, UUID projectId) {
        return Failed.to("find project", () -> projectRepository.findById(tx, projectId)).orElse(null);
    }

    static UUID queryProject(Ctx c) {
        String s = c.query("projectId");
        return s.isEmpty() ? null : Uuids.parse(s);
    }

    /** The projects the body names, else the one in the query. */
    static List<UUID> targetProjects(Ctx c, List<UUID> explicit) {
        if (explicit != null) {
            return explicit;
        }
        UUID projectId = queryProject(c);
        return projectId == null ? List.of() : List.of(projectId);
    }

    /** Shows the dashboard as the last tab of each project that does not show it yet. */
    void applyToProjects(Ctx c, Dashboard dashboard, Collection<UUID> projectIds) {
        Handle tx = Db.tx(c);
        DashboardRepository dashboards = dashboardRepository;
        for (UUID projectId : projectIds) {
            Project project = projectId == null ? null : project(tx, projectId);
            if (project == null || project.organizationId() == null || project.organizationId() != dashboard.organizationId()) {
                throw HttpException.invalid("All projects must belong to the dashboard's organization.");
            }
            requireProjectWrite(c, projectId);
            List<ProjectDashboard> assignments = Failed.to("list dashboard assignments",
                    () -> dashboards.findAssignmentsByProject(tx, projectId));
            if (assignments.stream().noneMatch(a -> a.dashboardId() == dashboard.id())) {
                int next = assignments.stream().mapToInt(a -> a.position() + 1).max().orElse(0);
                Failed.to("assign dashboard", () -> dashboards.assign(tx, projectId, dashboard.id(), Math.max(next, 0)));
            }
        }
    }

    static Integer createdBy(Ctx c) {
        int userId = AuthContext.userId(c);
        return userId > 0 ? userId : null;
    }

    static String validName(String raw) {
        String name = GoStrings.trimSpace(raw);
        if (name.isEmpty()) {
            throw HttpException.invalid("Name is required.");
        }
        if (GoFormat.runeCount(name) > Definitions.MAX_NAME_LENGTH) {
            throw HttpException.invalid("Name must be 100 characters or fewer.");
        }
        return name;
    }

    /** The dashboards a new name must differ from. */
    List<Dashboard> sameOrganization(Handle tx, int organizationId) {
        return Failed.to("check duplicate dashboard name",
                () -> dashboardRepository.findByOrganization(tx, organizationId));
    }

    static boolean nameTaken(List<Dashboard> dashboards, String name) {
        return dashboards.stream().anyMatch(d -> d.name().equalsIgnoreCase(name));
    }

    /**
     * Inserts the row.
     *
     * @param step  what an error says has failed
     * @param taken the message of a name two requests picked at once
     */
    Dashboard create(String step, Handle tx, Dashboard draft, String taken) {
        return Failed.to(step, () -> refusingDuplicate(taken, () -> draft.withId(dashboardRepository.create(tx, draft))));
    }

    void update(Handle tx, Dashboard dashboard, String taken) {
        Failed.to("update dashboard", () -> refusingDuplicate(taken, () -> {
            dashboardRepository.update(tx, dashboard);
            return dashboard;
        }));
    }

    private static Dashboard refusingDuplicate(String taken, Supplier<Dashboard> write) {
        try {
            return write.get();
        } catch (RuntimeException e) {
            throw Database.isUniqueViolation(e) ? HttpException.invalid(taken) : e;
        }
    }
}
