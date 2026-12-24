package com.tracewayapp.traceway.dashboards;

import com.tracewayapp.traceway.accounts.Models.UserOrganization;
import com.tracewayapp.traceway.accounts.OrganizationRepository;
import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.dashboards.DashboardModels.Dashboard;
import com.tracewayapp.traceway.dashboards.DashboardModels.DashboardAssignment;
import com.tracewayapp.traceway.dashboards.DashboardModels.Definition;
import com.tracewayapp.traceway.dashboards.DashboardModels.ListItem;
import com.tracewayapp.traceway.dashboards.DashboardModels.ProjectDashboard;
import com.tracewayapp.traceway.dashboards.DashboardModels.StarredWidget;
import com.tracewayapp.traceway.dashboards.DashboardModels.Widget;
import com.tracewayapp.traceway.dashboards.Definitions.InvalidWidgetException;
import com.tracewayapp.traceway.dashboards.Definitions.UnsupportedVersionException;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.Failed;
import com.tracewayapp.traceway.http.HttpException;
import com.tracewayapp.traceway.http.binding.Min;
import com.tracewayapp.traceway.http.binding.Required;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.json.Nullable;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.middleware.Bodies;
import com.tracewayapp.traceway.projects.Project;
import com.tracewayapp.traceway.projects.ProjectRepository;
import com.tracewayapp.traceway.util.GoFormat;
import com.tracewayapp.traceway.util.GoStrings;
import com.tracewayapp.traceway.util.Uuids;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.jdbi.v3.core.Handle;

/** {@code dashboards.controller.go}: the documents themselves and which projects show them. */
@Singleton
final class DashboardController {
    private static final String STALE = "The dashboard list is out of date. Please refresh and try again.";

    private final DashboardRepository dashboardRepository;
    private final ProjectRepository projectRepository;
    private final OrganizationRepository organizationRepository;
    private final DashboardAccess dashboardAccess;

    @Inject
    DashboardController(DashboardRepository dashboardRepository, ProjectRepository projectRepository,
            OrganizationRepository organizationRepository, DashboardAccess dashboardAccess) {
        this.dashboardRepository = dashboardRepository;
        this.projectRepository = projectRepository;
        this.organizationRepository = organizationRepository;
        this.dashboardAccess = dashboardAccess;
    }

    record CreateDashboardRequest(Integer organizationId, String name, String description, RawJson definition,
                                  List<UUID> applyToProjectIds) {}

    record UpdateDashboardRequest(@Nullable String name, @Nullable String description, RawJson definition) {}

    record ApplyDashboardRequest(@Required List<UUID> projectIds) {}

    record CopyDashboardRequest(Integer organizationId, String name, List<UUID> applyToProjectIds) {}

    record ReorderDashboardsRequest(@Required @Min(1) List<Integer> dashboardIds) {}

    private record WidgetView(String id, String title, String widgetType, RawJson config, boolean isStarred) {}

    private record DashboardResponse(int id, int organizationId, String name, String description, String templateKey,
                                     Instant createdAt, Instant updatedAt, List<UUID> appliedProjectIds,
                                     List<WidgetView> widgets) {}

    private record LibraryDashboard(int id, String name, String description, String templateKey, int widgetCount,
                                    List<UUID> appliedProjectIds, Instant updatedAt) {}

    private record LibraryOrganization(int id, String name, String role, List<LibraryDashboard> dashboards) {}

    void list(Ctx c) {
        Handle tx = Db.tx(c);
        UUID projectId = AuthContext.projectId(c);
        List<ListItem> items = Failed.to("list dashboards", () -> dashboardRepository.findByProject(tx, projectId)).stream()
                .map(ListItem::of).toList();
        String framework = Failed.to("find project", () -> projectRepository.findById(tx, projectId))
                .map(Project::framework).orElse("");
        c.json(200, GoJson.h("dashboards", items, "framework", framework,
                "canPopulateDefaults", items.isEmpty() && TemplateInstaller.defaultTemplate(framework) != null));
    }

    void library(Ctx c) {
        Handle tx = Db.tx(c);
        List<LibraryOrganization> organizations = new ArrayList<>();
        for (UserOrganization org : Failed.to("list organizations",
                () -> organizationRepository.findByUserIdWithRoles(tx, AuthContext.userId(c)))) {
            List<Dashboard> stored = Failed.to("list dashboards for organization " + org.id(),
                    () -> dashboardRepository.findByOrganization(tx, org.id()));
            Map<Integer, List<UUID>> applied = Failed.to("list dashboard assignments for organization " + org.id(),
                            () -> dashboardRepository.findAssignmentsByOrganization(tx, org.id())).stream()
                    .collect(Collectors.groupingBy(DashboardAssignment::dashboardId,
                            Collectors.mapping(DashboardAssignment::projectId, Collectors.toList())));
            List<LibraryDashboard> dashboards = stored.stream()
                    .map(d -> new LibraryDashboard(d.id(), d.name(), d.description(), d.templateKey(),
                            widgetCount(d.definition(), "dashboard " + d.id()), applied.getOrDefault(d.id(), List.of()),
                            d.updatedAt()))
                    .toList();
            organizations.add(new LibraryOrganization(org.id(), org.name(), org.role(), dashboards));
        }
        c.json(200, GoJson.h("organizations", organizations));
    }

    /** 0, and a line in the log, for a document that does not parse. */
    static int widgetCount(RawJson definition, String owner) {
        try {
            return Definitions.parse(definition).widgets().size();
        } catch (IOException e) {
            Log.error("failed to parse definition of " + owner, e);
            return 0;
        }
    }

    void create(Ctx c) {
        c.limitBody(DashboardAccess.MAX_BODY_BYTES);
        CreateDashboardRequest req = Bodies.bind(c, CreateDashboardRequest.class, "Invalid request body");
        if (req == null) {
            return;
        }
        Handle tx = Db.tx(c);
        int organizationId = dashboardAccess.targetOrganization(c, req.organizationId);
        dashboardAccess.requireOrganizationWrite(c, organizationId);
        String name = DashboardAccess.validName(req.name);
        if (DashboardAccess.nameTaken(dashboardAccess.sameOrganization(tx, organizationId), name)) {
            throw HttpException.invalid(DashboardAccess.NAME_TAKEN);
        }
        Dashboard dashboard = dashboardAccess.create("create dashboard", tx, Dashboard
                .draft(organizationId, name, req.description,
                Definitions.write(checkedWidgets(req.definition)), null, DashboardAccess.createdBy(c)),
                DashboardAccess.NAME_TAKEN);
        dashboardAccess.applyToProjects(c, dashboard, DashboardAccess.targetProjects(c, req.applyToProjectIds));
        c.json(201, ListItem.of(dashboard));
    }

    /** The widgets of a document the user sent. */
    private static List<Widget> checkedWidgets(RawJson definition) {
        try {
            return Definitions.withIds(Definitions.checked(Definitions.parse(definition).widgets()));
        } catch (UnsupportedVersionException e) {
            throw HttpException.invalid(Definitions.VERSION_PROBLEM);
        } catch (IOException e) {
            throw HttpException.invalid("Invalid dashboard definition JSON.");
        } catch (InvalidWidgetException e) {
            throw HttpException.invalid(e.getMessage());
        }
    }

    void get(Ctx c) {
        Handle tx = Db.tx(c);
        Dashboard d = dashboardAccess.readable(c);
        Definition definition = Definitions.stored(d);
        UUID projectId = DashboardAccess.queryProject(c);
        Set<String> starred = projectId == null ? Set.of()
                : Failed.to("load starred widgets", () -> dashboardRepository.findStarred(tx, projectId, d.id())).stream()
                        .map(StarredWidget::widgetId)
                        .collect(Collectors.toSet());
        List<WidgetView> widgets = definition.widgets().stream()
                .map(w -> new WidgetView(w.id(), w.title(), w.widgetType(), w.config(), starred.contains(w.id()))).toList();
        List<UUID> projects = assignments(tx, d).stream()
                .map(ProjectDashboard::projectId).toList();
        c.json(200, new DashboardResponse(d.id(), d.organizationId(), d.name(), d.description(), d.templateKey(),
                d.createdAt(), d.updatedAt(), projects, widgets));
    }

    private List<ProjectDashboard> assignments(Handle tx, Dashboard dashboard) {
        return Failed.to("list dashboard assignments",
                () -> dashboardRepository.findAssignmentsByDashboard(tx, dashboard.id()));
    }

    void update(Ctx c) {
        c.limitBody(DashboardAccess.MAX_BODY_BYTES);
        UpdateDashboardRequest req = Bodies.bind(c, UpdateDashboardRequest.class, "Invalid request body");
        if (req == null) {
            return;
        }
        Handle tx = Db.tx(c);
        Dashboard dashboard = dashboardAccess.writable(c);
        String name = dashboard.name();
        if (req.name != null) {
            name = DashboardAccess.validName(req.name);
            if (!name.equalsIgnoreCase(dashboard.name()) && DashboardAccess.nameTaken(
                    dashboardAccess.sameOrganization(tx, dashboard.organizationId()), name)) {
                throw HttpException.invalid(DashboardAccess.NAME_TAKEN);
            }
        }
        RawJson definition = dashboard.definition();
        if (req.definition != null && !req.definition.text().equals("null")) {
            Definition old = Definitions.stored(dashboard);
            List<Widget> widgets = checkedWidgets(req.definition);
            forgetRemovedWidgets(tx, dashboard, old, widgets);
            definition = Definitions.write(widgets);
        }
        Dashboard updated = dashboard.edited(name, req.description == null ? dashboard.description() : req.description,
                definition);
        dashboardAccess.update(tx, updated, DashboardAccess.NAME_TAKEN);
        c.json(200, ListItem.of(updated));
    }

    /** Removes the stars of the widgets a new document no longer has. */
    void forgetRemovedWidgets(Handle tx, Dashboard dashboard, Definition old, List<Widget> kept) {
        Set<String> ids = kept.stream().map(Widget::id).collect(Collectors.toSet());
        for (Widget w : old.widgets()) {
            if (!ids.contains(w.id())) {
                Failed.to("clean up starred widgets",
                        () -> dashboardRepository.unstarWidgetEverywhere(tx, dashboard.id(), w.id()));
            }
        }
    }

    /** Deleting a dashboard the caller cannot see answers as if it were gone. */
    void delete(Ctx c) {
        Handle tx = Db.tx(c);
        DashboardRepository dashboards = dashboardRepository;
        int id = DashboardAccess.dashboardId(c);
        Dashboard dashboard = Failed.to("delete dashboard", () -> dashboards.findById(tx, id)).orElse(null);
        String role = dashboard == null ? "" : dashboardAccess.organizationRole(c, dashboard.organizationId());
        if (!role.isEmpty()) {
            DashboardAccess.refuseReadonly(role);
            Failed.to("delete dashboard starred widgets", () -> dashboards.unstarDashboardEverywhere(tx, id));
            Failed.to("delete dashboard assignments", () -> dashboards.unassignEverywhere(tx, id));
            Failed.to("delete dashboard", () -> dashboards.delete(tx, id));
        }
        c.json(200, GoJson.h("deleted", true));
    }

    void apply(Ctx c) {
        ApplyDashboardRequest req = Bodies.bind(c, ApplyDashboardRequest.class, "Invalid request body");
        if (req == null) {
            return;
        }
        Dashboard dashboard = dashboardAccess.writable(c);
        Set<UUID> added = new LinkedHashSet<>(req.projectIds);
        for (ProjectDashboard a : assignments(Db.tx(c), dashboard)) {
            if (!added.remove(a.projectId())) {
                dashboardAccess.requireProjectWrite(c, a.projectId());
                removeFromProject(c, dashboard, a.projectId());
            }
        }
        dashboardAccess.applyToProjects(c, dashboard, added);
        c.json(200, GoJson.h("applied", true));
    }

    void unapply(Ctx c) {
        Dashboard dashboard = dashboardAccess.readable(c);
        UUID projectId = Uuids.parse(c.param("projectId"));
        if (projectId == null) {
            throw HttpException.badRequest("Invalid project id");
        }
        dashboardAccess.requireProjectWrite(c, projectId);
        removeFromProject(c, dashboard, projectId);
        c.json(200, GoJson.h("removed", true));
    }

    private void removeFromProject(Ctx c, Dashboard dashboard, UUID projectId) {
        Handle tx = Db.tx(c);
        Failed.to("clean up starred widgets",
                () -> dashboardRepository.unstarDashboard(tx, projectId, dashboard.id()));
        Failed.to("unassign dashboard", () -> dashboardRepository.unassign(tx, projectId, dashboard.id()));
    }

    void copy(Ctx c) {
        CopyDashboardRequest req = Bodies.bind(c, CopyDashboardRequest.class, "Invalid request body");
        if (req == null) {
            return;
        }
        Handle tx = Db.tx(c);
        Dashboard source = dashboardAccess.readable(c);
        int organizationId = req.organizationId == null ? source.organizationId() : req.organizationId;
        dashboardAccess.requireOrganizationWrite(c, organizationId);
        String name = GoStrings.trimSpace(req.name);
        name = GoFormat.truncateRunes(name.isEmpty() ? source.name() : name, Definitions.MAX_NAME_LENGTH);
        name = freeName(dashboardAccess.sameOrganization(tx, organizationId), name, " (copy)",
                DashboardAccess.NAME_TAKEN);
        Dashboard copy = dashboardAccess.create("copy dashboard", tx, Dashboard.draft(organizationId, name, source.description(),
                source.definition(), source.templateKey(), DashboardAccess.createdBy(c)), DashboardAccess.NAME_TAKEN);
        dashboardAccess.applyToProjects(c, copy, req.applyToProjectIds == null ? List.of() : req.applyToProjectIds);
        c.json(201, ListItem.of(copy));
    }

    /** The name with the suffix added as often as it takes; refused with {@code taken} past 100 bytes. */
    static String freeName(List<Dashboard> existing, String wanted, String suffix, String taken) {
        String name = wanted;
        while (DashboardAccess.nameTaken(existing, name)) {
            name += suffix;
            if (GoStrings.utf8Length(name) > Definitions.MAX_NAME_LENGTH) {
                throw HttpException.invalid(taken);
            }
        }
        return name;
    }

    void reorder(Ctx c) {
        ReorderDashboardsRequest req = Bodies.bind(c, ReorderDashboardsRequest.class, "Invalid request body");
        if (req == null) {
            return;
        }
        Handle tx = Db.tx(c);
        Map<Integer, ProjectDashboard> current = Failed.to("reorder dashboards",
                        () -> dashboardRepository.findAssignmentsByProject(tx, AuthContext.projectId(c))).stream()
                .collect(Collectors.toMap(ProjectDashboard::dashboardId, Function.identity()));
        requireSameIds(req.dashboardIds, current.keySet(), STALE);
        Failed.to("reorder dashboards", () -> {
            for (int position = 0; position < req.dashboardIds.size(); position++) {
                ProjectDashboard a = current.get(req.dashboardIds.get(position));
                if (a.position() != position) {
                    dashboardRepository.moveAssignment(tx, a.id(), position);
                }
            }
        });
        c.json(200, GoJson.h("reordered", true));
    }

    /** An order must name every id exactly once. */
    static <T> void requireSameIds(List<T> order, Set<T> current, String stale) {
        if (order.size() != current.size() || !new HashSet<>(order).equals(current)) {
            throw HttpException.invalid(stale);
        }
    }
}
