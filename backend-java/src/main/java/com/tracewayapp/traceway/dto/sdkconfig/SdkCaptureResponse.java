package com.tracewayapp.traceway.dto.sdkconfig;

import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.sdkconfig.SdkCapture;
import java.time.Instant;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** A capture and how far it has come. */
public record SdkCaptureResponse(@Nullable Instant deliveredAt, @Nullable Instant appliedAt, @Nullable Instant receivedAt,
        UUID id,
        UUID projectId, String label, RawJson conditions, RawJson actions, Instant expiresAt, @Nullable Instant cancelledAt,
        @Nullable Integer createdBy, Instant createdAt, boolean active, String status) {
    public static SdkCaptureResponse of(SdkCapture capture, Instant now) {
        return new SdkCaptureResponse(capture.deliveredAt(), capture.appliedAt(), capture.receivedAt(), capture.id(),
                capture.projectId(), capture.label(), capture.conditions(), capture.actions(), capture.expiresAt(),
                capture.cancelledAt(), capture.createdBy(), capture.createdAt(), capture.isActive(now), capture.status(now));
    }
}
