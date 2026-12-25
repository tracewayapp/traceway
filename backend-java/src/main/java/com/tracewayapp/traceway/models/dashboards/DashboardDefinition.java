package com.tracewayapp.traceway.models.dashboards;

import java.util.List;
import java.util.Optional;

/** The document stored in {@code dashboards.definition}; the order of the widgets is their display order. */
public record DashboardDefinition(int schemaVersion, List<Widget> widgets) {
    public Optional<Widget> find(String widgetId) {
        return widgets.stream().filter(widget -> widget.id().equals(widgetId)).findFirst();
    }
}
