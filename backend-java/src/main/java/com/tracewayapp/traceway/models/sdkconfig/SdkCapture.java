package com.tracewayapp.traceway.models.sdkconfig;

import com.tracewayapp.traceway.json.RawJson;
import java.time.Instant;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * A row of {@code sdk_captures}: until it expires or is cancelled, the clients it matches upload what they buffered and
 * stream everything. The three stages are each set once, by the first client that reaches them.
 */
public record SdkCapture(
        @Nullable Instant deliveredAt,
        @Nullable Instant appliedAt,
        @Nullable Instant receivedAt,
        UUID id,
        UUID projectId,
        String label,
        RawJson conditions,
        RawJson actions,
        Instant expiresAt,
        @Nullable Instant cancelledAt,
        @Nullable Integer createdBy,
        Instant createdAt) {
    /** One that starts now and no client has heard of yet. */
    public static SdkCapture started(UUID id, UUID projectId, String label, RawJson conditions, RawJson actions,
            Instant expiresAt,
            int createdBy, Instant now) {
        return new SdkCapture(null, null, null, id, projectId, label, conditions, actions, expiresAt, null, createdBy, now);
    }

    public boolean isActive(Instant now) {
        return cancelledAt == null && expiresAt.isAfter(now);
    }

    /** What the dashboard shows for it. */
    public String status(Instant now) {
        if (cancelledAt != null) {
            return "Cancelled";
        }
        if (!isActive(now)) {
            return receivedAt != null ? "Completed" : "Expired · no data received";
        }
        if (receivedAt != null) {
            return "Collecting";
        }
        if (appliedAt != null) {
            return "Applied · awaiting data";
        }
        return deliveredAt != null ? "Delivered · awaiting acknowledgement" : "Waiting for client";
    }
}
