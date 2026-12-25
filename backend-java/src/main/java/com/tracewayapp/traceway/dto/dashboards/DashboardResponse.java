package com.tracewayapp.traceway.dto.dashboards;

import com.tracewayapp.traceway.models.dashboards.Dashboard;
import com.tracewayapp.traceway.models.dashboards.Widget;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** A dashboard with its widgets and the projects that show it. */
public record DashboardResponse(int id, int organizationId, String name, String description, @Nullable String templateKey,
        Instant createdAt, Instant updatedAt, List<UUID> appliedProjectIds, List<StarrableWidget> widgets) {

    /** @param starred the ids of the widgets on the home page of the project that is open */
    public static DashboardResponse of(Dashboard dashboard, List<UUID> projects, List<Widget> widgets, Set<String> starred) {
        return new DashboardResponse(dashboard.id(), dashboard.organizationId(), dashboard.name(), dashboard.description(),
                dashboard.templateKey(), dashboard.createdAt(), dashboard.updatedAt(), projects,
                widgets.stream().map(widget -> StarrableWidget.of(widget, starred.contains(widget.id()))).toList());
    }
}
