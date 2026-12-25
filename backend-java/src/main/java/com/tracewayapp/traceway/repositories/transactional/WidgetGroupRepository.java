package com.tracewayapp.traceway.repositories.transactional;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** The widget groups of early releases, which nothing writes any more. */
@Repository
public class WidgetGroupRepository {
    private final JdbcClient jdbc;

    WidgetGroupRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public record Group(int id, UUID projectId, String name, String description, Integer createdBy, Instant createdAt,
                        Instant updatedAt, int organizationId, String projectName) {}

    public record GroupWidget(int id, String title, String widgetType, String config) {}

    public record Star(int widgetId, int position, int colSpan, String size, Instant createdAt) {}

    /** The groups that belong to an organization, in the order their projects showed them. */
    public List<Group> findAll() {
        return jdbc.sql("""
                        SELECT wg.id, wg.project_id, wg.name, COALESCE(wg.description, '') AS description, wg.created_by,
                            wg.created_at, wg.updated_at, p.organization_id, p.name AS project_name
                        FROM widget_groups wg JOIN projects p ON p.id = wg.project_id
                        WHERE p.organization_id IS NOT NULL
                        ORDER BY wg.project_id ASC, wg.is_default DESC, wg.name ASC""")
                .query(Group.class).list();
    }

    public int countWithoutOrganization() {
        return jdbc.sql("""
                        SELECT COUNT(*) FROM widget_groups wg JOIN projects p ON p.id = wg.project_id
                        WHERE p.organization_id IS NULL""")
                .query(Integer.class).single();
    }

    public List<GroupWidget> findWidgets(int groupId) {
        return jdbc.sql("""
                        SELECT id, title, widget_type, config FROM widget_group_widgets
                        WHERE widget_group_id = :group ORDER BY position ASC""")
                .param("group", groupId).query(GroupWidget.class).list();
    }

    public List<Star> findStars(int groupId) {
        return jdbc.sql("""
                        SELECT sw.widget_id, sw.position, sw.col_span, sw.size, sw.created_at
                        FROM starred_widgets sw JOIN widget_group_widgets wgw ON wgw.id = sw.widget_id
                        WHERE wgw.widget_group_id = :group ORDER BY sw.position ASC, sw.id ASC""")
                .param("group", groupId).query(Star.class).list();
    }
}
