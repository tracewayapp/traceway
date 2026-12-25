package com.tracewayapp.traceway.services.dashboards;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.dto.dashboards.HomeLayoutRequest;
import com.tracewayapp.traceway.dto.dashboards.HomeWidgetResponse;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.dashboards.Dashboard;
import com.tracewayapp.traceway.models.dashboards.DashboardDefinition;
import com.tracewayapp.traceway.models.dashboards.StarredWidget;
import com.tracewayapp.traceway.models.dashboards.Widget;
import com.tracewayapp.traceway.repositories.transactional.DashboardRepository;
import java.io.IOException;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;

/** The widgets a project starred for its home page, and how they are laid out there. */
@Service
public class StarredWidgetService {
    private final DashboardRepository dashboardRepository;
    private final DashboardAccess dashboardAccess;

    StarredWidgetService(DashboardRepository dashboardRepository, DashboardAccess dashboardAccess) {
        this.dashboardRepository = dashboardRepository;
        this.dashboardAccess = dashboardAccess;
    }

    /** The room a widget takes, as its dashboard keeps it in the widget's configuration. */
    private record Layout(int colSpan, String size) {
        private static final Set<String> SIZES = Set.of("sm", "md", "lg");

        /** The smallest one in place of what is missing or unknown. */
        static Layout of(Widget widget) {
            Layout stored;
            try {
                stored = RawJson.decode(widget.config(), Layout.class);
            } catch (JacksonException e) {
                stored = new Layout(0, "");
            }
            return new Layout(stored.colSpan < 1 || stored.colSpan > 3 ? 1 : stored.colSpan,
                    SIZES.contains(stored.size) ? stored.size : "sm");
        }
    }

    /** Stars a widget, or removes its star. Answers whether it has one now. */
    @Transactional
    public boolean toggle(int userId, UUID projectId, int dashboardId, String widgetId) {
        Dashboard dashboard = dashboardAccess.readable(userId, dashboardId);
        if (dashboardRepository.findApplied(projectId, dashboardId).isEmpty()) {
            throw ApiException.notFound("Dashboard is not applied to this project");
        }
        Widget widget = WidgetService.find(Definitions.stored(dashboard), widgetId);
        if (dashboardRepository.findStarred(projectId, dashboardId, widgetId).isPresent()) {
            dashboardRepository.unstar(projectId, dashboardId, widgetId);
            return false;
        }
        int next = dashboardRepository.findStarred(projectId).stream().mapToInt(star -> star.position() + 1).max().orElse(0);
        Layout layout = Layout.of(widget);
        dashboardRepository.star(new StarredWidget(0, projectId, dashboardId, widgetId, Math.max(next, 0), layout.colSpan,
                layout.size, Instant.now()));
        return true;
    }

    /** What the home page of a project shows. The widgets of a dashboard that cannot be read are left out. */
    public List<HomeWidgetResponse> list(UUID projectId) {
        Map<Integer, DashboardDefinition> definitions = new HashMap<>();
        for (Dashboard dashboard : dashboardRepository.findStarredDashboards(projectId)) {
            try {
                definitions.put(dashboard.id(), Definitions.parse(dashboard.definition()));
            } catch (IOException e) {
                Log.error("failed to parse definition of dashboard " + dashboard.id(), e);
            }
        }
        return dashboardRepository.findStarred(projectId).stream()
                .flatMap(star -> Optional.ofNullable(definitions.get(star.dashboardId()))
                        .flatMap(definition -> definition.find(star.widgetId()))
                        .map(widget -> HomeWidgetResponse.of(star, widget)).stream())
                .toList();
    }

    @Transactional
    public void reorder(UUID projectId, List<Integer> ids) {
        Map<Integer, StarredWidget> stars = dashboardRepository.findStarred(projectId).stream()
                .collect(Collectors.toMap(StarredWidget::id, Function.identity()));
        IdOrder.requireComplete(ids, stars.keySet(), IdOrder.STALE_WIDGETS);
        for (int position = 0; position < ids.size(); position++) {
            StarredWidget star = stars.get(ids.get(position));
            if (star.position() != position) {
                dashboardRepository.updateStarred(star.at(position));
            }
        }
    }

    @Transactional
    public StarredWidget resize(UUID projectId, int id, HomeLayoutRequest layout) {
        StarredWidget resized = dashboardRepository.findStarredById(projectId, id)
                .orElseThrow(() -> ApiException.notFound("Starred widget not found")).sized(layout.colSpan(), layout.size());
        dashboardRepository.updateStarred(resized);
        return resized;
    }
}
