package com.tracewayapp.traceway.repositories.transactional;

import com.tracewayapp.traceway.db.Rows;
import com.tracewayapp.traceway.models.notifications.NotificationChannel;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Where the rules of a project deliver to. */
@Repository
public class NotificationChannelRepository {
    private static final String SELECT = "SELECT id, project_id, name, channel_type, config, enabled, created_by, created_at,"
            + " updated_at FROM notification_channels ";

    private final JdbcClient jdbc;

    NotificationChannelRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public List<NotificationChannel> findByProject(UUID projectId) {
        return jdbc.sql(SELECT + "WHERE project_id = :project_id ORDER BY created_at DESC")
                .param("project_id", projectId).query(NotificationChannel.class).list();
    }

    /** Every escalation channel of the organization's projects; callers match policy ids from the config. */
    public List<NotificationChannel> findEscalationByOrganization(int organizationId) {
        return jdbc.sql("SELECT nc.id, nc.project_id, nc.name, nc.channel_type, nc.config, nc.enabled, nc.created_by,"
                        + " nc.created_at, nc.updated_at FROM notification_channels nc JOIN projects p ON p.id = nc.project_id"
                        + " WHERE p.organization_id = :organization_id AND nc.channel_type = 'escalation'"
                        + " ORDER BY nc.name ASC, nc.id ASC")
                .param("organization_id", organizationId).query(NotificationChannel.class).list();
    }

    public Optional<NotificationChannel> findById(int id) {
        return jdbc.sql(SELECT + "WHERE id = :id").param("id", id).query(NotificationChannel.class).optional();
    }

    public int create(NotificationChannel channel) {
        return Rows.insert(jdbc, "notification_channels", channel);
    }

    public void update(NotificationChannel channel) {
        Rows.update(jdbc, "notification_channels", channel);
    }

    public void delete(int id) {
        jdbc.sql("DELETE FROM notification_channels WHERE id = :id").param("id", id).update();
    }
}
