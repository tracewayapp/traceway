package com.tracewayapp.traceway.models.dashboards;

import com.tracewayapp.traceway.json.RawJson;

public record Widget(String id, String title, String widgetType, RawJson config) {
    public Widget withId(String id) {
        return new Widget(id, title, widgetType, config);
    }
}
