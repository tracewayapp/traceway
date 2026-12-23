package com.tracewayapp.traceway.sdkconfig;

import com.tracewayapp.traceway.json.RawJson;

import java.time.Instant;
import java.util.UUID;

/**
 * A row of {@code sdk_captures}: until it expires or is cancelled, the clients it matches upload what they buffered and
 * stream everything. The three stages are each set once, by the first client that reaches them.
 */
public record SdkCapture(
        Instant deliveredAt,
        Instant appliedAt,
        Instant receivedAt,
        UUID id,
        UUID projectId,
        String label,
        RawJson conditions,
        RawJson actions,
        Instant expiresAt,
        Instant cancelledAt,
        Integer createdBy,
        Instant createdAt) {
    boolean isActive(Instant now) {
        return cancelledAt == null && expiresAt.isAfter(now);
    }

    /** What the dashboard shows for it. */
    String status(Instant now) {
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
