package com.tracewayapp.traceway.dto.dashboards;

import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.dashboards.Widget;
import org.jspecify.annotations.Nullable;

/** A widget of a dashboard, and whether the home page of the open project shows it too. */
public record StarrableWidget(String id, String title, String widgetType, @Nullable RawJson config, boolean isStarred) {
    static StarrableWidget of(Widget widget, boolean starred) {
        return new StarrableWidget(widget.id(), widget.title(), widget.widgetType(), widget.config(), starred);
    }
}
