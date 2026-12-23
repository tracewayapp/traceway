package com.tracewayapp.traceway.outbox;

import com.tracewayapp.traceway.json.RawJson;
import java.time.Instant;
import java.util.UUID;

/** {@code models.OutboxDelivery}: one persisted notification send. {@code adapterConfig} can hold secrets. */
public record OutboxDelivery(int id, String kind, String status, String adapterType, RawJson adapterConfig, RawJson message,
                             int attempts, Instant nextAttemptAt, Instant claimedAt, String cancelKey,
                             Integer pageNotificationId, Integer ruleId, UUID projectId, String channelName,
                             String lastError, Instant createdAt, Instant sentAt) {
    public static final String KIND_RULE = "rule";
    public static final String KIND_PAGE = "page";
    public static final String KIND_VERIFICATION = "verification";
    public static final String PENDING = "pending";
    public static final String SENT = "sent";
    public static final String FAILED = "failed";

    OutboxDelivery claimed() {
        return new OutboxDelivery(id, kind, status, adapterType, adapterConfig, message, attempts + 1, nextAttemptAt,
                claimedAt, cancelKey, pageNotificationId, ruleId, projectId, channelName, lastError, createdAt, sentAt);
    }
}
