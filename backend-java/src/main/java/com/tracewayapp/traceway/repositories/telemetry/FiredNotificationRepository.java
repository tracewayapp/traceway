package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.models.notifications.FiredNotification;
import com.tracewayapp.traceway.models.notifications.NotificationHistoryEntry;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** The notification history, in the telemetry database. */
public interface FiredNotificationRepository {
    record History(List<NotificationHistoryEntry> items, long total) {}

    void insert(FiredNotification n);

    /** Newest first; null bounds are open. */
    History findByProject(UUID projectId, int page, int pageSize, String search, Instant from, Instant to);

    /** When each rule was last sent. */
    Map<Integer, Instant> findLastFiredPerRule();
}
