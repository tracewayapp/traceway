package com.tracewayapp.traceway.models.notifications;

import com.tracewayapp.traceway.json.RawJson;
import java.time.Instant;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** One queued notification. {@code adapterConfig} is what the adapter needs to send it and can hold secrets. */
public record OutboxDelivery(int id, String kind, String status, String adapterType, RawJson adapterConfig, RawJson message,
        int attempts, Instant nextAttemptAt, @Nullable Instant claimedAt, String cancelKey, @Nullable Integer pageNotificationId,
        @Nullable Integer ruleId, @Nullable UUID projectId, String channelName, String lastError, Instant createdAt,
        @Nullable Instant sentAt) {
    public static final String KIND_RULE = "rule";
    public static final String KIND_PAGE = "page";
    public static final String KIND_VERIFICATION = "verification";
    public static final String PENDING = "pending";
    public static final String SENT = "sent";
    public static final String FAILED = "failed";

    /** As it is once a worker has taken it for another attempt. */
    public OutboxDelivery claimed() {
        return new OutboxDelivery(id, kind, status, adapterType, adapterConfig, message, attempts + 1, nextAttemptAt,
                claimedAt, cancelKey, pageNotificationId, ruleId, projectId, channelName, lastError, createdAt, sentAt);
    }
}
