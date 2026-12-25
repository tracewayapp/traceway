package com.tracewayapp.traceway.dto.dashboards;

import com.tracewayapp.traceway.models.dashboards.Dashboard;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** A dashboard in the library of an organization. */
public record LibraryDashboard(int id, String name, String description, @Nullable String templateKey, int widgetCount,
        List<UUID> appliedProjectIds, Instant updatedAt) {

    public static LibraryDashboard of(Dashboard dashboard, int widgetCount, List<UUID> projects) {
        return new LibraryDashboard(dashboard.id(), dashboard.name(), dashboard.description(), dashboard.templateKey(),
                widgetCount, projects, dashboard.updatedAt());
    }
}
