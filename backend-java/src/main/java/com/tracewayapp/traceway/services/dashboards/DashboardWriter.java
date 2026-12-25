package com.tracewayapp.traceway.services.dashboards;

import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.dashboards.Dashboard;
import com.tracewayapp.traceway.models.dashboards.Widget;
import com.tracewayapp.traceway.repositories.transactional.DashboardRepository;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Component;

/** Saves dashboards. Two requests may pick the same name at once, which only the database sees. */
@Component
class DashboardWriter {
    private final DashboardRepository dashboardRepository;

    DashboardWriter(DashboardRepository dashboardRepository) {
        this.dashboardRepository = dashboardRepository;
    }

    /** @param taken what to answer when another dashboard has the name */
    Dashboard insert(Dashboard draft, String taken) {
        try {
            return draft.withId(dashboardRepository.create(draft));
        } catch (DuplicateKeyException e) {
            throw ApiException.invalid(taken);
        }
    }

    /** @param taken what to answer when another dashboard has the name */
    void update(Dashboard dashboard, String taken) {
        try {
            dashboardRepository.update(dashboard);
        } catch (DuplicateKeyException e) {
            throw ApiException.invalid(taken);
        }
    }

    /** Takes the stars from the widgets a dashboard has and a new list of them leaves out. */
    void removeStarsOfLost(Dashboard dashboard, List<Widget> kept) {
        Set<String> ids = kept.stream().map(Widget::id).collect(Collectors.toSet());
        for (Widget widget : Definitions.stored(dashboard).widgets()) {
            if (!ids.contains(widget.id())) {
                dashboardRepository.unstarWidgetEverywhere(dashboard.id(), widget.id());
            }
        }
    }
}
