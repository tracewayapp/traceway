package com.tracewayapp.traceway.dashboards;

import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.dashboards.DashboardModels.Dashboard;
import com.tracewayapp.traceway.dashboards.DashboardModels.Definition;
import com.tracewayapp.traceway.dashboards.DashboardModels.StarredWidget;
import com.tracewayapp.traceway.dashboards.DashboardModels.Widget;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.Failed;
import com.tracewayapp.traceway.http.HttpException;
import com.tracewayapp.traceway.http.binding.Min;
import com.tracewayapp.traceway.http.binding.Required;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.middleware.Bodies;
import com.tracewayapp.traceway.util.GoFormat;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.jdbi.v3.core.Handle;

/** The widgets a project starred for its home page, and how they are laid out there. */
final class StarController {
    private StarController() {}

    private static final Set<String> SIZES = Set.of("sm", "md", "lg");

    record ReorderStarredRequest(@Required @Min(1) List<Integer> ids) {}

    record UpdateStarredLayoutRequest(int colSpan, String size) {}

    private record Layout(int colSpan, String size) {
        /** The size the widget has on its dashboard, or the smallest one. */
        static Layout of(Widget widget) {
            Layout stored;
            try {
                stored = RawJson.decode(widget.config(), Layout.class);
            } catch (IOException e) {
                stored = new Layout(0, "");
            }
            return new Layout(stored.colSpan < 1 || stored.colSpan > 3 ? 1 : stored.colSpan,
                    SIZES.contains(stored.size) ? stored.size : "sm");
        }
    }

    private record StarredView(int id, int dashboardId, String widgetId, String title, String widgetType, RawJson config,
                               int homePosition, int homeColSpan, String homeSize) {}

    static void toggle(Ctx c) {
        Handle tx = Db.tx(c);
        DashboardRepository dashboards = DashboardRepository.get();
        UUID projectId = AuthContext.projectId(c);
        Dashboard dashboard = DashboardAccess.readable(c);
        if (Failed.to("check dashboard assignment", () -> dashboards.findApplied(tx, projectId, dashboard.id())).isEmpty()) {
            throw HttpException.notFound("Dashboard is not applied to this project");
        }
        Definition definition = Definitions.stored(dashboard);
        Widget widget = definition.widgets().get(WidgetController.find(c, definition));
        boolean starred = Failed.to("toggle star", () -> toggle(tx, projectId, dashboard.id(), widget));
        c.json(200, GoJson.h("id", widget.id(), "isStarred", starred));
    }

    /** Whether the widget has a star now. */
    private static boolean toggle(Handle tx, UUID projectId, int dashboardId, Widget widget) {
        DashboardRepository dashboards = DashboardRepository.get();
        if (dashboards.findStarred(tx, projectId, dashboardId, widget.id()).isPresent()) {
            dashboards.unstar(tx, projectId, dashboardId, widget.id());
            return false;
        }
        int next = dashboards.findStarred(tx, projectId).stream().mapToInt(s -> s.position() + 1).max().orElse(0);
        Layout layout = Layout.of(widget);
        dashboards.star(tx, new StarredWidget(0, projectId, dashboardId, widget.id(), Math.max(next, 0), layout.colSpan,
                layout.size, Instant.now()));
        return true;
    }

    static void list(Ctx c) {
        Handle tx = Db.tx(c);
        UUID projectId = AuthContext.projectId(c);
        List<StarredWidget> starred = Failed.to("list starred widgets",
                () -> DashboardRepository.get().findStarred(tx, projectId));
        Map<Integer, Definition> definitions = new HashMap<>();
        for (Dashboard d : Failed.to("load starred dashboards",
                () -> DashboardRepository.get().findStarredDashboards(tx, projectId))) {
            try {
                definitions.put(d.id(), Definitions.parse(d.definition()));
            } catch (IOException e) {
                Log.error("failed to parse definition of dashboard " + d.id(), e);
            }
        }
        List<StarredView> views = new ArrayList<>();
        for (StarredWidget s : starred) {
            Definition definition = definitions.get(s.dashboardId());
            int index = definition == null ? -1 : definition.find(s.widgetId());
            if (index >= 0) {
                Widget w = definition.widgets().get(index);
                views.add(new StarredView(s.id(), s.dashboardId(), s.widgetId(), w.title(), w.widgetType(), w.config(),
                        s.position(), s.colSpan(), s.size()));
            }
        }
        c.json(200, views);
    }

    static void reorder(Ctx c) {
        ReorderStarredRequest req = Bodies.bind(c, ReorderStarredRequest.class, "Invalid request body");
        if (req == null) {
            return;
        }
        Handle tx = Db.tx(c);
        Map<Integer, StarredWidget> byId = Failed.to("reorder starred widgets",
                        () -> DashboardRepository.get().findStarred(tx, AuthContext.projectId(c))).stream()
                .collect(Collectors.toMap(StarredWidget::id, Function.identity()));
        DashboardController.requireSameIds(req.ids, byId.keySet(), WidgetController.STALE);
        Failed.to("reorder starred widgets", () -> {
            for (int position = 0; position < req.ids.size(); position++) {
                StarredWidget s = byId.get(req.ids.get(position));
                if (s.position() != position) {
                    DashboardRepository.get().updateStarred(tx, s.at(position));
                }
            }
        });
        c.json(200, GoJson.h("reordered", true));
    }

    static void updateLayout(Ctx c) {
        Integer id = GoFormat.atoi(c.param("id"));
        if (id == null) {
            throw HttpException.badRequest("Invalid starred widget id");
        }
        UpdateStarredLayoutRequest req = Bodies.bind(c, UpdateStarredLayoutRequest.class, "Invalid request body");
        if (req == null) {
            return;
        }
        if (req.colSpan < 1 || req.colSpan > 3) {
            throw HttpException.invalid("Width must be between 1 and 3 columns.");
        }
        if (!SIZES.contains(req.size)) {
            throw HttpException.invalid("Height must be one of: sm, md, lg.");
        }
        Handle tx = Db.tx(c);
        StarredWidget updated = Failed.to("update starred widget layout", () -> {
            StarredWidget sized = DashboardRepository.get().findStarredById(tx, AuthContext.projectId(c), id)
                    .orElseThrow(() -> HttpException.notFound("Starred widget not found")).sized(req.colSpan, req.size);
            DashboardRepository.get().updateStarred(tx, sized);
            return sized;
        });
        c.json(200, updated);
    }
}
