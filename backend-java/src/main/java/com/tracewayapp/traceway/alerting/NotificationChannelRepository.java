package com.tracewayapp.traceway.alerting;

import com.tracewayapp.traceway.alerting.AlertModels.NotificationChannel;
import com.tracewayapp.traceway.db.Repositories;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.jdbi.v3.core.Handle;

public interface NotificationChannelRepository {
    static NotificationChannelRepository get() {
        return Repositories.get(NotificationChannelRepository.class);
    }

    List<NotificationChannel> findByProject(Handle tx, UUID projectId);

    /** Every escalation channel of the organization's projects; callers match policy ids from the config. */
    List<NotificationChannel> findEscalationByOrganization(Handle tx, int organizationId);

    Optional<NotificationChannel> findById(Handle tx, int id);

    int create(Handle tx, NotificationChannel channel);

    void update(Handle tx, NotificationChannel channel);

    void delete(Handle tx, int id);
}
