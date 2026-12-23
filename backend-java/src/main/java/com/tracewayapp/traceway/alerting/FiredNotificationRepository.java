package com.tracewayapp.traceway.alerting;

import com.tracewayapp.traceway.alerting.AlertModels.FiredNotification;
import com.tracewayapp.traceway.alerting.AlertModels.NotificationHistoryEntry;
import com.tracewayapp.traceway.db.Repositories;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** The notification history, in the telemetry database. */
public interface FiredNotificationRepository {
    static FiredNotificationRepository get() {
        return Repositories.get(FiredNotificationRepository.class);
    }

    record History(List<NotificationHistoryEntry> items, long total) {}

    void insert(FiredNotification n);

    /** Newest first; null bounds are open. */
    History findByProject(UUID projectId, int page, int pageSize, String search, Instant from, Instant to);

    /** When each rule was last sent. */
    Map<Integer, Instant> findLastFiredPerRule();
}
