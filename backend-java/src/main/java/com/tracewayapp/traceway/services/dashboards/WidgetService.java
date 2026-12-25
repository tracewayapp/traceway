package com.tracewayapp.traceway.services.dashboards;

import com.tracewayapp.traceway.dto.dashboards.WidgetRequest;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.dashboards.Dashboard;
import com.tracewayapp.traceway.models.dashboards.DashboardDefinition;
import com.tracewayapp.traceway.models.dashboards.Widget;
import com.tracewayapp.traceway.repositories.transactional.DashboardRepository;
import com.tracewayapp.traceway.services.dashboards.Definitions.InvalidWidgetException;
import com.tracewayapp.traceway.util.Strings;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** The widgets of one dashboard. Each change writes the document anew. */
@Service
public class WidgetService {
    private final DashboardAccess dashboardAccess;
    private final DashboardRepository dashboardRepository;

    WidgetService(DashboardAccess dashboardAccess, DashboardRepository dashboardRepository) {
        this.dashboardAccess = dashboardAccess;
        this.dashboardRepository = dashboardRepository;
    }

    @Transactional
    public Widget add(int userId, int dashboardId, WidgetRequest request) {
        String type = widgetType(request);
        RawJson config = request.config() == null ? RawJson.EMPTY_OBJECT : request.config();
        requireConfig(type, config);
        Dashboard dashboard = dashboardAccess.writable(userId, dashboardId);
        List<Widget> widgets = new ArrayList<>(Definitions.stored(dashboard).widgets());
        if (widgets.size() >= Definitions.MAX_WIDGETS) {
            throw ApiException.invalid(Definitions.TOO_MANY_WIDGETS);
        }
        String id = Definitions.newWidgetId(widgets.stream().map(Widget::id).collect(Collectors.toSet()));
        Widget widget = new Widget(id, request.title(), type, config);
        widgets.add(widget);
        save(dashboard, widgets);
        return widget;
    }

    @Transactional
    public Widget update(int userId, int dashboardId, String widgetId, WidgetRequest request) {
        String type = widgetType(request);
        if (request.config() != null) {
            requireConfig(type, request.config());
        }
        Dashboard dashboard = dashboardAccess.writable(userId, dashboardId);
        DashboardDefinition definition = Definitions.stored(dashboard);
        Widget before = find(definition, widgetId);
        if (request.config() == null && !type.equals(before.widgetType())) {
            // The stored sources must suit the new type, as a rating bar takes no PromQL.
            requireConfig(type, before.config());
        }
        Widget after = new Widget(widgetId, request.title(), type, request.config() == null ? before.config() : request.config());
        save(dashboard, definition.widgets().stream().map(widget -> widget == before ? after : widget).toList());
        return after;
    }

    private static String widgetType(WidgetRequest request) {
        String type = Strings.trimSpace(request.widgetType());
        if (!Definitions.isWidgetType(type)) {
            throw ApiException.invalid(Definitions.WIDGET_TYPE_PROBLEM);
        }
        return type;
    }

    private static void requireConfig(String type, @Nullable RawJson config) {
        try {
            Definitions.checkConfig(type, config);
        } catch (InvalidWidgetException e) {
            throw ApiException.invalid(e.getMessage());
        }
    }

    static Widget find(DashboardDefinition definition, String widgetId) {
        return definition.find(widgetId).orElseThrow(() -> ApiException.notFound("Widget not found"));
    }

    /** Removes a widget and its stars. One the dashboard does not have is gone already. */
    @Transactional
    public void delete(int userId, int dashboardId, String widgetId) {
        Dashboard dashboard = dashboardAccess.writable(userId, dashboardId);
        DashboardDefinition definition = Definitions.stored(dashboard);
        definition.find(widgetId).ifPresent(widget -> {
            dashboardRepository.unstarWidgetEverywhere(dashboardId, widgetId);
            save(dashboard, definition.widgets().stream().filter(other -> other != widget).toList());
        });
    }

    @Transactional
    public void reorder(int userId, int dashboardId, List<String> widgetIds) {
        Dashboard dashboard = dashboardAccess.writable(userId, dashboardId);
        Map<String, Widget> widgets = Definitions.stored(dashboard).widgets().stream()
                .collect(Collectors.toMap(Widget::id, Function.identity(), (_, last) -> last));
        IdOrder.requireComplete(widgetIds, widgets.keySet(), IdOrder.STALE_WIDGETS);
        save(dashboard, widgetIds.stream().map(widgets::get).toList());
    }

    private void save(Dashboard dashboard, List<Widget> widgets) {
        dashboardRepository.update(dashboard.edited(dashboard.name(), dashboard.description(), Definitions.write(widgets)));
    }
}
