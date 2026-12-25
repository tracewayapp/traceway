package com.tracewayapp.traceway.dto.dashboards;

import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.dashboards.StarredWidget;
import com.tracewayapp.traceway.models.dashboards.Widget;
import org.jspecify.annotations.Nullable;

/** A starred widget as the home page of a project shows it. */
public record HomeWidgetResponse(int id, int dashboardId, String widgetId, String title, String widgetType,
        @Nullable RawJson config, int homePosition, int homeColSpan, String homeSize) {

    public static HomeWidgetResponse of(StarredWidget starred, Widget widget) {
        return new HomeWidgetResponse(starred.id(), starred.dashboardId(), starred.widgetId(), widget.title(),
                widget.widgetType(), widget.config(), starred.position(), starred.colSpan(), starred.size());
    }
}
