package com.tracewayapp.traceway.services.dashboards;

import com.tracewayapp.traceway.dto.dashboards.DashboardBundle;
import com.tracewayapp.traceway.dto.dashboards.DashboardDocument;
import com.tracewayapp.traceway.dto.dashboards.DashboardImportRequest;
import com.tracewayapp.traceway.dto.dashboards.DashboardImportResponse;
import com.tracewayapp.traceway.dto.dashboards.DashboardSummaryResponse;
import com.tracewayapp.traceway.dto.dashboards.GrafanaImportRefusal;
import com.tracewayapp.traceway.dto.dashboards.GrafanaImportRequest;
import com.tracewayapp.traceway.dto.dashboards.GrafanaImportResponse;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.dashboards.Dashboard;
import com.tracewayapp.traceway.models.dashboards.Widget;
import com.tracewayapp.traceway.repositories.transactional.DashboardRepository;
import com.tracewayapp.traceway.security.BearerIdentity;
import com.tracewayapp.traceway.services.dashboards.Definitions.InvalidWidgetException;
import com.tracewayapp.traceway.services.grafana.GrafanaConverter;
import com.tracewayapp.traceway.services.grafana.GrafanaConverter.Converted;
import com.tracewayapp.traceway.util.Quoting;
import com.tracewayapp.traceway.util.Strings;
import com.tracewayapp.traceway.util.TextFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;

/** Dashboards as files: export, import, and the import of a Grafana export. */
@Service
public class DashboardTransferService {
    private static final String CREATE = "create";
    private static final String UPSERT = "upsert";
    private static final String IMPORT_SUFFIX = " (imported)";

    private final DashboardRepository dashboardRepository;
    private final DashboardAccess dashboardAccess;
    private final DashboardPlacement dashboardPlacement;
    private final DashboardWriter dashboardWriter;

    DashboardTransferService(DashboardRepository dashboardRepository, DashboardAccess dashboardAccess,
            DashboardPlacement dashboardPlacement, DashboardWriter dashboardWriter) {
        this.dashboardRepository = dashboardRepository;
        this.dashboardAccess = dashboardAccess;
        this.dashboardPlacement = dashboardPlacement;
        this.dashboardWriter = dashboardWriter;
    }

    public DashboardDocument export(int userId, int id) {
        return document(dashboardAccess.readable(userId, id));
    }

    public DashboardBundle exportOrganization(int userId, int organizationId) {
        dashboardAccess.requireMember(userId, organizationId);
        return new DashboardBundle(Definitions.SCHEMA_VERSION, dashboardRepository.findByOrganization(organizationId).stream()
                .map(DashboardTransferService::document).toList());
    }

    private static DashboardDocument document(Dashboard dashboard) {
        return new DashboardDocument(Definitions.SCHEMA_VERSION, dashboard.name(), dashboard.description(),
                Definitions.stored(dashboard).widgets());
    }

    /**
     * Takes in every dashboard of a file, or none of them.
     *
     * @param openProject the project the user has open, null when the page did not say
     */
    @Transactional
    public DashboardImportResponse importFile(BearerIdentity user, @Nullable UUID openProject, DashboardImportRequest request) {
        boolean replaces = request.mode().equals(UPSERT);
        if (!replaces && !request.mode().isEmpty() && !request.mode().equals(CREATE)) {
            throw ApiException.invalid("mode must be \"create\" or \"upsert\".");
        }
        List<DashboardDocument> documents = documents(request.data());
        if (user.isAgent()) {
            requireAgentScope(user.userId(), openProject, request);
        }
        int organizationId = dashboardPlacement.organization(user.userId(), request.organizationId(), openProject);
        List<UUID> projects = DashboardPlacement.projects(request.applyToProjectIds(), openProject);
        int created = 0;
        List<DashboardSummaryResponse> imported = new ArrayList<>();
        for (int i = 0; i < documents.size(); i++) {
            Draft draft = draft(i + 1, documents.get(i));
            List<Dashboard> existing = dashboardRepository.findByOrganization(organizationId);
            Dashboard replaced = !replaces ? null : existing.stream()
                    .filter(dashboard -> dashboard.name().equalsIgnoreCase(draft.name)).findFirst().orElse(null);
            Dashboard saved = replaced == null ? add(user.userId(), organizationId, existing, draft) : replace(replaced, draft);
            created += replaced == null ? 1 : 0;
            dashboardPlacement.show(user.userId(), saved, projects);
            imported.add(DashboardSummaryResponse.of(saved));
        }
        return new DashboardImportResponse(created, imported, imported.size() - created);
    }

    /** A file is one exported dashboard, or a bundle of them. */
    private static List<DashboardDocument> documents(RawJson file) {
        DashboardBundle bundle = bundle(file);
        if (bundle != null) {
            if (!Definitions.supportedVersion(bundle.schemaVersion())) {
                throw ApiException.invalid(Definitions.VERSION_PROBLEM);
            }
            return bundle.dashboards();
        }
        DashboardDocument document;
        try {
            document = RawJson.decode(file, DashboardDocument.class);
        } catch (JacksonException e) {
            throw ApiException.invalid("The file is not valid dashboard JSON.");
        }
        if ((document.widgets() == null || document.widgets().isEmpty()) && Strings.trimSpace(document.name()).isEmpty()) {
            throw ApiException.invalid("The file contains no dashboards.");
        }
        return List.of(document);
    }

    /** Null for a file that is none, which is then read as one dashboard to say what is wrong with it. */
    private static @Nullable DashboardBundle bundle(RawJson file) {
        try {
            DashboardBundle bundle = RawJson.decode(file, DashboardBundle.class);
            return bundle.dashboards() == null || bundle.dashboards().isEmpty() ? null : bundle;
        } catch (JacksonException e) {
            return null;
        }
    }

    /** What an agent may do was decided for the open project, so its import cannot name another one. */
    private void requireAgentScope(int userId, @Nullable UUID openProject, DashboardImportRequest request) {
        if (request.organizationId() != null || request.applyToProjectIds() != null) {
            throw ApiException.invalid("Agent imports use the selected project's organization and apply only to that project;"
                    + " omit organizationId and applyToProjectIds.");
        }
        if (openProject == null) {
            throw ApiException.badRequest("projectId is required");
        }
        dashboardAccess.requireProjectWrite(userId, openProject);
    }

    /** A dashboard of a file, checked. */
    private record Draft(String name, String description, List<Widget> widgets) {}

    /** @param number which one of the file it is, counted from 1 */
    private static Draft draft(int number, @Nullable DashboardDocument document) {
        String name;
        try {
            if (document != null && !Definitions.supportedVersion(document.schemaVersion())) {
                throw ApiException.invalid(Definitions.VERSION_PROBLEM);
            }
            name = DashboardNames.valid(document == null ? "" : document.name());
        } catch (ApiException e) {
            throw ApiException.invalid("Dashboard " + number + ": " + e.getMessage());
        }
        try {
            List<Widget> widgets = document.widgets() == null ? List.of() : document.widgets();
            return new Draft(name, document.description(), Definitions.withIds(Definitions.checked(widgets)));
        } catch (InvalidWidgetException e) {
            throw ApiException.invalid("Dashboard " + Quoting.quote(name) + ": " + e.getMessage());
        }
    }

    private Dashboard replace(Dashboard dashboard, Draft draft) {
        dashboardWriter.removeStarsOfLost(dashboard, draft.widgets);
        Dashboard edited = dashboard.edited(dashboard.name(), draft.description, Definitions.write(draft.widgets));
        dashboardWriter.update(edited, DashboardNames.taken(draft.name));
        return edited;
    }

    private Dashboard add(int userId, int organizationId, List<Dashboard> existing, Draft draft) {
        String name = DashboardNames.free(existing, draft.name, IMPORT_SUFFIX, DashboardNames.taken(draft.name));
        return dashboardWriter.insert(Dashboard.draft(organizationId, name, draft.description, Definitions.write(draft.widgets),
                null, userId), DashboardNames.taken(name));
    }

    /** @param openProject the project the user has open, null when the page did not say */
    @Transactional
    public GrafanaImportResponse importGrafana(int userId, @Nullable UUID openProject, GrafanaImportRequest request) {
        int organizationId = dashboardPlacement.organization(userId, request.organizationId(), openProject);
        Converted converted;
        try {
            converted = GrafanaConverter.convert(request.grafana());
        } catch (JacksonException e) {
            throw ApiException.invalid("The file is not a valid Grafana dashboard export.");
        }
        if (converted.widgets().isEmpty()) {
            throw refusal("No panels could be converted from this Grafana dashboard.", converted);
        }
        List<Widget> widgets;
        try {
            widgets = Definitions.checked(converted.widgets());
        } catch (InvalidWidgetException e) {
            throw refusal(e.getMessage(), converted);
        }
        String name = DashboardNames.free(dashboardRepository.findByOrganization(organizationId),
                TextFormat.truncateRunes(converted.name(), DashboardNames.MAX_LENGTH), IMPORT_SUFFIX,
                DashboardNames.taken(converted.name()));
        Dashboard dashboard = dashboardWriter.insert(Dashboard.draft(organizationId, name, converted.description(),
                Definitions.write(widgets), null, userId), DashboardNames.TAKEN);
        dashboardPlacement.show(userId, dashboard, DashboardPlacement.projects(request.applyToProjectIds(), openProject));
        return new GrafanaImportResponse(DashboardSummaryResponse.of(dashboard), converted.warnings());
    }

    private static ApiException refusal(String message, Converted converted) {
        return new ApiException(422, message, new GrafanaImportRefusal(message, converted.warnings()));
    }
}
