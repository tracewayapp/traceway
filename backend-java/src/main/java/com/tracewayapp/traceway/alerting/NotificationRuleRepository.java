package com.tracewayapp.traceway.alerting;

import com.tracewayapp.traceway.alerting.AlertModels.NotificationRule;
import com.tracewayapp.traceway.alerting.AlertModels.NotificationRuleWithChannel;
import com.tracewayapp.traceway.db.Repositories;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.jdbi.v3.core.Handle;

public interface NotificationRuleRepository {
    static NotificationRuleRepository get() {
        return Repositories.get(NotificationRuleRepository.class);
    }

    List<NotificationRuleWithChannel> findByProjectWithChannel(Handle tx, UUID projectId);

    Optional<NotificationRule> findById(Handle tx, int id);

    Optional<NotificationRule> findByIdForUpdate(Handle tx, int id);

    List<NotificationRuleWithChannel> findEnabledPolledRules(Handle tx);

    List<NotificationRuleWithChannel> findEnabledEventRules(Handle tx, UUID projectId);

    int create(Handle tx, NotificationRule rule);

    void update(Handle tx, NotificationRule rule);

    void delete(Handle tx, int id);

    void updateEnabled(Handle tx, int id, boolean enabled);

    void updateSnoozedUntil(Handle tx, int id, Instant snoozedUntil);
}
