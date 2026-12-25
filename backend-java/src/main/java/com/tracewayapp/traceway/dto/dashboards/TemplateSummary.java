package com.tracewayapp.traceway.dto.dashboards;

import com.tracewayapp.traceway.models.dashboards.DashboardTemplate;

/** A template as the gallery shows it. */
public record TemplateSummary(String key, String name, String description, String category, int widgetCount) {
    public static TemplateSummary of(DashboardTemplate template, int widgetCount) {
        return new TemplateSummary(template.key(), template.name(), template.description(), template.category(), widgetCount);
    }
}
