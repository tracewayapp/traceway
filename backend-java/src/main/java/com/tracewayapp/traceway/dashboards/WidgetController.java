package com.tracewayapp.traceway.dashboards;

import com.tracewayapp.traceway.dashboards.DashboardModels.Dashboard;
import com.tracewayapp.traceway.dashboards.DashboardModels.Definition;
import com.tracewayapp.traceway.dashboards.DashboardModels.Widget;
import com.tracewayapp.traceway.dashboards.Definitions.InvalidWidgetException;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.Failed;
import com.tracewayapp.traceway.http.HttpException;
import com.tracewayapp.traceway.http.binding.Min;
import com.tracewayapp.traceway.http.binding.Required;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.middleware.Bodies;
import com.tracewayapp.traceway.util.GoStrings;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/** The widgets of one dashboard: each change rewrites the document. */
@Singleton
final class WidgetController {
    static final String STALE = "The widget list is out of date. Please refresh and try again.";

    private final DashboardAccess dashboardAccess;
    private final DashboardRepository dashboardRepository;

    @Inject
    WidgetController(DashboardAccess dashboardAccess, DashboardRepository dashboardRepository) {
        this.dashboardAccess = dashboardAccess;
        this.dashboardRepository = dashboardRepository;
    }

    record AddWidgetRequest(String title, @Required String widgetType, RawJson config) {}

    record ReorderWidgetsRequest(@Required @Min(1) List<String> widgetIds) {}

    void add(Ctx c) {
        AddWidgetRequest req = bind(c);
        if (req == null) {
            return;
        }
        RawJson config = req.config == null ? RawJson.EMPTY_OBJECT : req.config;
        Widget draft = checked(req, config);
        Dashboard dashboard = dashboardAccess.writable(c);
        Definition definition = Definitions.stored(dashboard);
        if (definition.widgets().size() >= Definitions.MAX_WIDGETS) {
            throw HttpException.invalid(Definitions.TOO_MANY_WIDGETS);
        }
        Widget widget = draft.withId(Definitions.newWidgetId(
                definition.widgets().stream().map(Widget::id).collect(Collectors.toSet())));
        List<Widget> widgets = new ArrayList<>(definition.widgets());
        widgets.add(widget);
        save(c, dashboard, widgets);
        c.json(201, widget);
    }

    /** A body without a config keeps the stored one. */
    void update(Ctx c) {
        AddWidgetRequest req = bind(c);
        if (req == null) {
            return;
        }
        Widget draft = checked(req, req.config);
        Dashboard dashboard = dashboardAccess.writable(c);
        Definition definition = Definitions.stored(dashboard);
        int index = find(c, definition);
        Widget stored = definition.widgets().get(index);
        if (req.config == null && !draft.widgetType().equals(stored.widgetType())) {
            // The stored sources must suit the new type, as a rating bar takes no PromQL.
            checkConfig(draft.widgetType(), stored.config());
        }
        Widget updated = new Widget(stored.id(), draft.title(), draft.widgetType(),
                req.config == null ? stored.config() : req.config);
        List<Widget> widgets = new ArrayList<>(definition.widgets());
        widgets.set(index, updated);
        save(c, dashboard, widgets);
        c.json(200, updated);
    }

    private static AddWidgetRequest bind(Ctx c) {
        c.limitBody(DashboardAccess.MAX_BODY_BYTES);
        return Bodies.bind(c, AddWidgetRequest.class, "Invalid request body");
    }

    private static Widget checked(AddWidgetRequest req, RawJson config) {
        String type = GoStrings.trimSpace(req.widgetType);
        if (config != null) {
            checkConfig(type, config);
        }
        String title = GoStrings.trimSpace(req.title);
        if (title.isEmpty()) {
            throw HttpException.invalid("Title is required.");
        }
        if (!Definitions.isWidgetType(type)) {
            throw HttpException.invalid(Definitions.WIDGET_TYPE_PROBLEM);
        }
        return new Widget("", title, type, config);
    }

    private static void checkConfig(String type, RawJson config) {
        try {
            Definitions.checkConfig(type, config == null ? new RawJson("") : config);
        } catch (InvalidWidgetException e) {
            throw HttpException.invalid(e.getMessage());
        }
    }

    static int find(Ctx c, Definition definition) {
        int index = definition.find(c.param("wid"));
        if (index < 0) {
            throw HttpException.notFound("Widget not found");
        }
        return index;
    }

    void delete(Ctx c) {
        Dashboard dashboard = dashboardAccess.writable(c);
        Definition definition = Definitions.stored(dashboard);
        String widgetId = c.param("wid");
        int index = definition.find(widgetId);
        if (index >= 0) {
            List<Widget> widgets = new ArrayList<>(definition.widgets());
            widgets.remove(index);
            Failed.to("delete starred widget",
                    () -> dashboardRepository.unstarWidgetEverywhere(Db.tx(c), dashboard.id(), widgetId));
            save(c, dashboard, widgets);
        }
        c.json(200, GoJson.h("deleted", true));
    }

    void reorder(Ctx c) {
        ReorderWidgetsRequest req = Bodies.bind(c, ReorderWidgetsRequest.class, "Invalid request body");
        if (req == null) {
            return;
        }
        Dashboard dashboard = dashboardAccess.writable(c);
        Map<String, Widget> byId = Definitions.stored(dashboard).widgets().stream()
                .collect(Collectors.toMap(Widget::id, Function.identity(), (a, b) -> b));
        DashboardController.requireSameIds(req.widgetIds, byId.keySet(), STALE);
        save(c, dashboard, req.widgetIds.stream().map(byId::get).toList());
        c.json(200, GoJson.h("reordered", true));
    }

    private void save(Ctx c, Dashboard dashboard, List<Widget> widgets) {
        Failed.to("update dashboard definition", () -> dashboardRepository.update(Db.tx(c),
                dashboard.edited(dashboard.name(), dashboard.description(), Definitions.write(widgets))));
    }
}
