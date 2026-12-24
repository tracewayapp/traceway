package com.tracewayapp.traceway.dashboards.backfill;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.dashboards.DashboardModels.Dashboard;
import com.tracewayapp.traceway.dashboards.DashboardModels.StarredWidget;
import com.tracewayapp.traceway.dashboards.DashboardModels.Widget;
import com.tracewayapp.traceway.dashboards.DashboardRepository;
import com.tracewayapp.traceway.dashboards.Definitions;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.util.GoFormat;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.jdbi.v3.core.Handle;

/** Turns the widget groups of early releases, which belonged to one project, into dashboards of its organization. */
@Singleton
final class WidgetGroups {
    private static final int MAX_NAME_LENGTH = 100;

    private final DashboardRepository dashboardRepository;

    @Inject
    WidgetGroups(DashboardRepository dashboardRepository) {
        this.dashboardRepository = dashboardRepository;
    }

    record Group(int id, UUID projectId, String name, String description, Integer createdBy, Instant createdAt,
                 Instant updatedAt, int organizationId, String projectName) {}

    record GroupWidget(int id, String title, String widgetType, String config) {}

    record Star(int widgetId, int position, int colSpan, String size, Instant createdAt) {}

    int convert(Handle tx) {
        if (count(tx, "SELECT COUNT(*) FROM dashboards") > 0) {
            return 0;
        }
        int orphans = count(tx, """
                SELECT COUNT(*) FROM widget_groups wg JOIN projects p ON p.id = wg.project_id
                WHERE p.organization_id IS NULL""");
        if (orphans > 0) {
            Log.logf("dashboards backfill: skipping %d widget group(s) whose project has no organization;"
                    + " the widget_groups table keeps their data", orphans);
        }
        List<Group> groups = tx.createQuery("""
                        SELECT wg.id, wg.project_id, wg.name, COALESCE(wg.description, '') AS description, wg.created_by,
                            wg.created_at, wg.updated_at, p.organization_id, p.name AS project_name
                        FROM widget_groups wg JOIN projects p ON p.id = wg.project_id
                        WHERE p.organization_id IS NOT NULL
                        ORDER BY wg.project_id ASC, wg.is_default DESC, wg.name ASC""")
                .mapTo(Group.class).list();
        Map<UUID, Integer> positions = new HashMap<>();
        Map<Integer, Set<String>> usedNames = new HashMap<>();
        for (Group group : groups) {
            Set<String> used = usedNames.computeIfAbsent(group.organizationId, id -> new HashSet<>());
            String name = uniqueName(used, group.name, group.projectName);
            used.add(name.toLowerCase(Locale.ROOT));
            convert(tx, group, name, positions.merge(group.projectId, 1, Integer::sum) - 1);
        }
        return groups.size();
    }

    private static int count(Handle tx, String query) {
        return tx.createQuery(query).mapTo(Integer.class).one();
    }

    private void convert(Handle tx, Group group, String name, int position) {
        List<GroupWidget> stored = tx.createQuery("""
                        SELECT id, title, widget_type, config FROM widget_group_widgets
                        WHERE widget_group_id = :group ORDER BY position ASC""")
                .bind("group", group.id).mapTo(GroupWidget.class).list();
        Map<Integer, String> widgetIds = new HashMap<>();
        List<Widget> widgets = new ArrayList<>();
        for (GroupWidget w : stored) {
            String id = Definitions.newWidgetId(Set.copyOf(widgetIds.values()));
            widgetIds.put(w.id, id);
            boolean empty = w.config == null || w.config.isEmpty();
            widgets.add(new Widget(id, w.title, w.widgetType, empty ? RawJson.EMPTY_OBJECT : new RawJson(w.config)));
        }
        DashboardRepository dashboards = dashboardRepository;
        int dashboardId = dashboards.create(tx, new Dashboard(0, group.organizationId, name, group.description,
                Definitions.write(widgets), null, group.createdBy, group.createdAt, group.updatedAt));
        dashboards.assign(tx, group.projectId, dashboardId, position, group.createdAt);
        List<Star> stars = tx.createQuery("""
                        SELECT sw.widget_id, sw.position, sw.col_span, sw.size, sw.created_at
                        FROM starred_widgets sw JOIN widget_group_widgets wgw ON wgw.id = sw.widget_id
                        WHERE wgw.widget_group_id = :group ORDER BY sw.position ASC, sw.id ASC""")
                .bind("group", group.id).mapTo(Star.class).list();
        for (Star s : stars) {
            dashboards.star(tx, new StarredWidget(0, group.projectId, dashboardId, widgetIds.get(s.widgetId), s.position,
                    s.colSpan, s.size, s.createdAt));
        }
    }

    /** Two projects may each have had an "Overview": the second is named after its project, and numbered if need be. */
    static String uniqueName(Set<String> used, String groupName, String projectName) {
        String base = GoFormat.truncateRunes(groupName, MAX_NAME_LENGTH);
        String name = base;
        for (int n = 1; used.contains(name.toLowerCase(Locale.ROOT)); n++) {
            name = suffixed(base, projectName, n);
        }
        return name;
    }

    private static String suffixed(String base, String projectName, int n) {
        String numeral = n > 1 ? " " + n : "";
        String project = GoFormat.truncateRunes(projectName, MAX_NAME_LENGTH - 4 - numeral.length());
        String suffix = " (" + project + ")" + numeral;
        return GoFormat.truncateRunes(base, Math.max(1, MAX_NAME_LENGTH - GoFormat.runeCount(suffix))) + suffix;
    }
}
