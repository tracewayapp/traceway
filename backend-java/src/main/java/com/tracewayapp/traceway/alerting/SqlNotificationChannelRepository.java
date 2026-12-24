package com.tracewayapp.traceway.alerting;

import com.tracewayapp.traceway.alerting.AlertModels.NotificationChannel;
import com.tracewayapp.traceway.db.Rows;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.jdbi.v3.core.Handle;

/** SQLite and PostgreSQL. */
@Singleton
final class SqlNotificationChannelRepository implements NotificationChannelRepository {
    private static final String SELECT = "SELECT id, project_id, name, channel_type, config, enabled, created_by, created_at,"
            + " updated_at FROM notification_channels ";

    @Inject
    SqlNotificationChannelRepository() {
}

    @Override
    public List<NotificationChannel> findByProject(Handle tx, UUID projectId) {
        return tx.createQuery(SELECT + "WHERE project_id = :project_id ORDER BY created_at DESC")
                .bind("project_id", projectId).mapTo(NotificationChannel.class).list();
    }

    /** Every escalation channel of the organization's projects; callers match policy ids from the config. */
    @Override
    public List<NotificationChannel> findEscalationByOrganization(Handle tx, int organizationId) {
        return tx.createQuery("SELECT nc.id, nc.project_id, nc.name, nc.channel_type, nc.config, nc.enabled, nc.created_by,"
                        + " nc.created_at, nc.updated_at FROM notification_channels nc JOIN projects p ON p.id = nc.project_id"
                        + " WHERE p.organization_id = :organization_id AND nc.channel_type = 'escalation'"
                        + " ORDER BY nc.name ASC, nc.id ASC")
                .bind("organization_id", organizationId).mapTo(NotificationChannel.class).list();
    }

    @Override
    public Optional<NotificationChannel> findById(Handle tx, int id) {
        return tx.createQuery(SELECT + "WHERE id = :id").bind("id", id).mapTo(NotificationChannel.class).findFirst();
    }

    @Override
    public int create(Handle tx, NotificationChannel channel) {
        return Rows.insert(tx, "notification_channels", channel);
    }

    @Override
    public void update(Handle tx, NotificationChannel channel) {
        Rows.update(tx, "notification_channels", channel);
    }

    @Override
    public void delete(Handle tx, int id) {
        tx.createUpdate("DELETE FROM notification_channels WHERE id = :id").bind("id", id).execute();
    }
}
