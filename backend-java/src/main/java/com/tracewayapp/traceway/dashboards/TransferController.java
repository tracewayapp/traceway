package com.tracewayapp.traceway.dashboards;

import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.auth.BearerIdentity;
import com.tracewayapp.traceway.dashboards.DashboardModels.BundleExport;
import com.tracewayapp.traceway.dashboards.DashboardModels.Dashboard;
import com.tracewayapp.traceway.dashboards.DashboardModels.DashboardExport;
import com.tracewayapp.traceway.dashboards.DashboardModels.ListItem;
import com.tracewayapp.traceway.dashboards.DashboardModels.Widget;
import com.tracewayapp.traceway.dashboards.Definitions.InvalidWidgetException;
import com.tracewayapp.traceway.dashboards.grafana.GrafanaConverter.Converted;
import com.tracewayapp.traceway.dashboards.grafana.GrafanaConverter;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.Failed;
import com.tracewayapp.traceway.http.HttpException;
import com.tracewayapp.traceway.http.binding.Required;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.middleware.Bodies;
import com.tracewayapp.traceway.util.GoFormat;
import com.tracewayapp.traceway.util.GoQuote;
import com.tracewayapp.traceway.util.GoStrings;
import com.tracewayapp.traceway.util.Uuids;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.jdbi.v3.core.Handle;

/** Dashboards as JSON files: export, import and the Grafana importer. */
@Singleton
final class TransferController {
    private final DashboardAccess dashboardAccess;
    private final DashboardRepository dashboardRepository;
    private final DashboardController dashboardController;

    @Inject
    TransferController(DashboardAccess dashboardAccess, DashboardRepository dashboardRepository,
            DashboardController dashboardController) {
        this.dashboardAccess = dashboardAccess;
        this.dashboardRepository = dashboardRepository;
        this.dashboardController = dashboardController;
    }

    record ImportDashboardsRequest(Integer organizationId, String mode, @Required RawJson data,
                                   List<UUID> applyToProjectIds) {}

    record ImportGrafanaRequest(Integer organizationId, @Required RawJson grafana, List<UUID> applyToProjectIds) {}

    void export(Ctx c) {
        c.json(200, exported(dashboardAccess.readable(c)));
    }

    private static DashboardExport exported(Dashboard d) {
        return new DashboardExport(Definitions.SCHEMA_VERSION, d.name(), d.description(), Definitions.stored(d).widgets());
    }

    void exportOrganization(Ctx c) {
        Integer organizationId = GoFormat.atoi(c.query("organizationId"));
        if (organizationId == null) {
            throw HttpException.badRequest("organizationId query param is required");
        }
        if (dashboardAccess.organizationRole(c, organizationId).isEmpty()) {
            throw HttpException.notFound("Organization not found");
        }
        List<DashboardExport> dashboards = listed(Db.tx(c), organizationId).stream()
                .map(TransferController::exported).toList();
        c.json(200, new BundleExport(Definitions.SCHEMA_VERSION, dashboards));
    }

    private List<Dashboard> listed(Handle tx, int organizationId) {
        return Failed.to("list dashboards", () -> dashboardRepository.findByOrganization(tx, organizationId));
    }

    void importDashboards(Ctx c) {
        c.limitBody(DashboardAccess.MAX_BODY_BYTES);
        ImportDashboardsRequest req = Bodies.bind(c, ImportDashboardsRequest.class, "Invalid request body");
        if (req == null) {
            return;
        }
        boolean upsert = req.mode.equals("upsert");
        if (!upsert && !req.mode.isEmpty() && !req.mode.equals("create")) {
            throw HttpException.invalid("mode must be \"create\" or \"upsert\".");
        }
        List<DashboardExport> docs = documents(req.data);
        requireAgentScope(c, req);
        int organizationId = dashboardAccess.targetOrganization(c, req.organizationId);
        dashboardAccess.requireOrganizationWrite(c, organizationId);
        List<UUID> projects = DashboardAccess.targetProjects(c, req.applyToProjectIds);

        int created = 0;
        List<ListItem> items = new ArrayList<>();
        for (int i = 0; i < docs.size(); i++) {
            Imported imported = importOne(c, organizationId, i + 1, docs.get(i), upsert);
            created += imported.created ? 1 : 0;
            dashboardAccess.applyToProjects(c, imported.dashboard, projects);
            items.add(ListItem.of(imported.dashboard));
        }
        c.json(201, GoJson.h("dashboards", items, "created", created, "updated", items.size() - created));
    }

    /** One exported dashboard, or a bundle of them. */
    private static List<DashboardExport> documents(RawJson raw) {
        try {
            BundleExport bundle = RawJson.decode(raw, BundleExport.class);
            if (bundle.dashboards() != null && !bundle.dashboards().isEmpty()) {
                if (!Definitions.supportedVersion(bundle.schemaVersion())) {
                    throw HttpException.invalid(Definitions.VERSION_PROBLEM);
                }
                return bundle.dashboards();
            }
        } catch (IOException e) {
            // Not a bundle: read it as one dashboard, which reports what is wrong.
        }
        DashboardExport doc;
        try {
            doc = RawJson.decode(raw, DashboardExport.class);
        } catch (IOException e) {
            throw HttpException.invalid("The file is not valid dashboard JSON.");
        }
        if ((doc.widgets() == null || doc.widgets().isEmpty()) && GoStrings.trimSpace(doc.name()).isEmpty()) {
            throw HttpException.invalid("The file contains no dashboards.");
        }
        return List.of(doc);
    }

    /** Agent policy and auditing are scoped to the query project, never a body override. */
    private void requireAgentScope(Ctx c, ImportDashboardsRequest req) {
        BearerIdentity identity = AuthContext.identity(c);
        if (identity == null || !identity.isAgent()) {
            return;
        }
        if (req.organizationId != null || req.applyToProjectIds != null) {
            throw new HttpException(422, "Agent imports use the selected project's organization and apply only to that project;"
                    + " omit organizationId and applyToProjectIds.");
        }
        UUID projectId = Uuids.parse(c.query("projectId"));
        if (projectId == null) {
            throw HttpException.badRequest("projectId is required");
        }
        dashboardAccess.requireProjectWrite(c, projectId);
    }

    private record Imported(Dashboard dashboard, boolean created) {}

    private Imported importOne(Ctx c, int organizationId, int number, DashboardExport doc, boolean upsert) {
        if (doc == null || !Definitions.supportedVersion(doc.schemaVersion())) {
            throw HttpException.invalid("Dashboard " + number + ": "
                    + (doc == null ? "Name is required." : Definitions.VERSION_PROBLEM));
        }
        String name;
        try {
            name = DashboardAccess.validName(doc.name());
        } catch (HttpException r) {
            throw HttpException.invalid("Dashboard " + number + ": " + r.getMessage());
        }
        List<Widget> widgets;
        try {
            widgets = Definitions.withIds(Definitions.checked(doc.widgets() == null ? List.of() : doc.widgets()));
        } catch (InvalidWidgetException e) {
            throw HttpException.invalid("Dashboard " + GoQuote.quote(name) + ": " + e.getMessage());
        }
        RawJson definition = Definitions.write(widgets);

        Handle tx = Db.tx(c);
        List<Dashboard> existing = listed(tx, organizationId);
        Dashboard target = upsert
                ? existing.stream().filter(d -> d.name().equalsIgnoreCase(name)).findFirst().orElse(null) : null;
        if (target != null) {
            dashboardController.forgetRemovedWidgets(tx, target, Definitions.stored(target), widgets);
            Dashboard updated = target.edited(target.name(), doc.description(), definition);
            dashboardAccess.update(tx, updated, alreadyExists(name));
            return new Imported(updated, false);
        }
        String free = DashboardController.freeName(existing, name, " (imported)", alreadyExists(name));
        Dashboard dashboard = dashboardAccess.create("import dashboard", tx, Dashboard
                .draft(organizationId, free, doc.description(),
                definition, null, DashboardAccess.createdBy(c)), alreadyExists(free));
        return new Imported(dashboard, true);
    }

    private static String alreadyExists(String name) {
        return "A dashboard named " + GoQuote.quote(name) + " already exists.";
    }

    void importGrafana(Ctx c) {
        c.limitBody(DashboardAccess.MAX_BODY_BYTES);
        ImportGrafanaRequest req = Bodies.bind(c, ImportGrafanaRequest.class, "Invalid request body");
        if (req == null) {
            return;
        }
        int organizationId = dashboardAccess.targetOrganization(c, req.organizationId);
        dashboardAccess.requireOrganizationWrite(c, organizationId);

        Converted converted;
        try {
            converted = GrafanaConverter.convert(req.grafana);
        } catch (IOException e) {
            throw HttpException.invalid("The file is not a valid Grafana dashboard export.");
        }
        if (converted.widgets().isEmpty()) {
            throw refused("No panels could be converted from this Grafana dashboard.", converted);
        }
        List<Widget> widgets;
        try {
            widgets = Definitions.checked(converted.widgets());
        } catch (InvalidWidgetException e) {
            throw refused(e.getMessage(), converted);
        }

        Handle tx = Db.tx(c);
        String name = DashboardController.freeName(listed(tx, organizationId),
                GoFormat.truncateRunes(converted.name(), Definitions.MAX_NAME_LENGTH), " (imported)",
                alreadyExists(converted.name()));
        Dashboard dashboard = dashboardAccess.create("import Grafana dashboard", tx, Dashboard.draft(organizationId, name,
                converted.description(), Definitions.write(widgets), null, DashboardAccess.createdBy(c)), DashboardAccess.NAME_TAKEN);
        dashboardAccess.applyToProjects(c, dashboard, DashboardAccess.targetProjects(c, req.applyToProjectIds));
        c.json(201, GoJson.h("dashboard", ListItem.of(dashboard), "warnings", converted.warnings()));
    }

    private static HttpException refused(String message, Converted converted) {
        return new HttpException(422, message, GoJson.h("error", message, "warnings", converted.warnings()));
    }
}
