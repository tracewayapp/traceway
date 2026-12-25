package com.tracewayapp.traceway.dto.dashboards;

import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.dashboards.Widget;
import org.jspecify.annotations.Nullable;

/** A widget of a dashboard. */
public record WidgetResponse(String id, String title, String widgetType, @Nullable RawJson config) {
    public static WidgetResponse of(Widget widget) {
        return new WidgetResponse(widget.id(), widget.title(), widget.widgetType(), widget.config());
    }
}
