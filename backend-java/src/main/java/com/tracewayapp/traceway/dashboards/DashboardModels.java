package com.tracewayapp.traceway.dashboards;

import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.json.RawJson;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** The rows and documents of {@code models/dashboards.model.go}. */
public final class DashboardModels {
    private DashboardModels() {}

    public record Dashboard(int id, int organizationId, String name, String description, RawJson definition,
                            String templateKey, Integer createdBy, Instant createdAt, Instant updatedAt) {
        /** A new row: the database picks the id. */
        static Dashboard draft(int organizationId, String name, String description, RawJson definition, String templateKey,
                               Integer createdBy) {
            Instant now = Instant.now();
            return new Dashboard(0, organizationId, name, description, definition, templateKey, createdBy, now, now);
        }

        Dashboard withId(int id) {
            return new Dashboard(id, organizationId, name, description, definition, templateKey, createdBy, createdAt, updatedAt);
        }

        /** The same dashboard changed just now. */
        public Dashboard edited(String name, String description, RawJson definition) {
            return new Dashboard(id, organizationId, name, description, definition, templateKey, createdBy, createdAt,
                    Instant.now());
        }
    }

    public record ProjectDashboard(int id, UUID projectId, int dashboardId, int position, Instant createdAt) {}

    public record DashboardAssignment(int dashboardId, UUID projectId) {}

    public record DashboardTemplate(int id, String key, String name, String description, String category, RawJson definition,
                                    Instant createdAt, Instant updatedAt) {}

    public record StarredWidget(int id, UUID projectId, int dashboardId, String widgetId, int position, int colSpan,
                                String size, Instant createdAt) {
        StarredWidget at(int position) {
            return new StarredWidget(id, projectId, dashboardId, widgetId, position, colSpan, size, createdAt);
        }

        StarredWidget sized(int colSpan, String size) {
            return new StarredWidget(id, projectId, dashboardId, widgetId, position, colSpan, size, createdAt);
        }
    }

    /** The document stored in {@code dashboards.definition}; the order of the widgets is their display order. */
    public record Definition(int schemaVersion, List<Widget> widgets) {
        public Definition withWidgets(List<Widget> widgets) {
            return new Definition(schemaVersion, widgets);
        }

        /** The index of a widget, -1 when the dashboard has none of that id. */
        public int find(String widgetId) {
            for (int i = 0; i < widgets.size(); i++) {
                if (widgets.get(i).id().equals(widgetId)) {
                    return i;
                }
            }
            return -1;
        }
    }

    public record Widget(String id, String title, String widgetType, RawJson config) {
        public Widget withId(String id) {
            return new Widget(id, title, widgetType, config);
        }
    }

    record DashboardExport(int schemaVersion, String name, @OmitEmpty String description, List<Widget> widgets) {}

    record BundleExport(int schemaVersion, List<DashboardExport> dashboards) {}

    record ListItem(int id, String name, String description, int organizationId, String templateKey) {
        static ListItem of(Dashboard d) {
            return new ListItem(d.id, d.name, d.description, d.organizationId, d.templateKey);
        }
    }
}
