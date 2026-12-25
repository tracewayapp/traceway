package com.tracewayapp.traceway.services.dashboards.backfill;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.dashboards.Dashboard;
import com.tracewayapp.traceway.models.dashboards.StarredWidget;
import com.tracewayapp.traceway.models.dashboards.Widget;
import com.tracewayapp.traceway.repositories.transactional.DashboardRepository;
import com.tracewayapp.traceway.repositories.transactional.WidgetGroupRepository;
import com.tracewayapp.traceway.repositories.transactional.WidgetGroupRepository.Group;
import com.tracewayapp.traceway.repositories.transactional.WidgetGroupRepository.GroupWidget;
import com.tracewayapp.traceway.repositories.transactional.WidgetGroupRepository.Star;
import com.tracewayapp.traceway.services.dashboards.Definitions;
import com.tracewayapp.traceway.util.TextFormat;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;

/** Turns the widget groups of early releases, which belonged to one project, into dashboards of its organization. */
@Service
class WidgetGroups {
    private static final int MAX_NAME_LENGTH = 100;

    private final WidgetGroupRepository widgetGroupRepository;
    private final DashboardRepository dashboardRepository;

    WidgetGroups(WidgetGroupRepository widgetGroupRepository, DashboardRepository dashboardRepository) {
        this.widgetGroupRepository = widgetGroupRepository;
        this.dashboardRepository = dashboardRepository;
    }

    int convert() {
        if (dashboardRepository.exists()) {
            return 0;
        }
        int orphans = widgetGroupRepository.countWithoutOrganization();
        if (orphans > 0) {
            Log.info("dashboards backfill: skipping %d widget group(s) whose project has no organization;"
                    + " the widget_groups table keeps their data", orphans);
        }
        List<Group> groups = widgetGroupRepository.findAll();
        Map<UUID, Integer> positions = new HashMap<>();
        Map<Integer, Set<String>> usedNames = new HashMap<>();
        for (Group group : groups) {
            Set<String> used = usedNames.computeIfAbsent(group.organizationId(), id -> new HashSet<>());
            String name = uniqueName(used, group.name(), group.projectName());
            used.add(name.toLowerCase(Locale.ROOT));
            convert(group, name, positions.merge(group.projectId(), 1, Integer::sum) - 1);
        }
        return groups.size();
    }

    private void convert(Group group, String name, int position) {
        List<GroupWidget> stored = widgetGroupRepository.findWidgets(group.id());
        Map<Integer, String> widgetIds = new HashMap<>();
        List<Widget> widgets = new ArrayList<>();
        for (GroupWidget w : stored) {
            String id = Definitions.newWidgetId(Set.copyOf(widgetIds.values()));
            widgetIds.put(w.id(), id);
            boolean empty = w.config() == null || w.config().isEmpty();
            widgets.add(new Widget(id, w.title(), w.widgetType(), empty ? RawJson.EMPTY_OBJECT : new RawJson(w.config())));
        }
        int dashboardId = dashboardRepository.create(new Dashboard(0, group.organizationId(), name, group.description(),
                Definitions.write(widgets), null, group.createdBy(), group.createdAt(), group.updatedAt()));
        dashboardRepository.assign(group.projectId(), dashboardId, position, group.createdAt());
        List<Star> stars = widgetGroupRepository.findStars(group.id());
        for (Star s : stars) {
            dashboardRepository.star(new StarredWidget(0, group.projectId(), dashboardId, widgetIds.get(s.widgetId()), s.position(),
                    s.colSpan(), s.size(), s.createdAt()));
        }
    }

    /** Two projects may each have had an "Overview": the second is named after its project, and numbered if need be. */
    static String uniqueName(Set<String> used, String groupName, String projectName) {
        String base = TextFormat.truncateRunes(groupName, MAX_NAME_LENGTH);
        String name = base;
        for (int n = 1; used.contains(name.toLowerCase(Locale.ROOT)); n++) {
            name = suffixed(base, projectName, n);
        }
        return name;
    }

    private static String suffixed(String base, String projectName, int n) {
        String numeral = n > 1 ? " " + n : "";
        String project = TextFormat.truncateRunes(projectName, MAX_NAME_LENGTH - 4 - numeral.length());
        String suffix = " (" + project + ")" + numeral;
        return TextFormat.truncateRunes(base, Math.max(1, MAX_NAME_LENGTH - TextFormat.runeCount(suffix))) + suffix;
    }
}
