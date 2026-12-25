package com.tracewayapp.traceway.models.synthetics;

import java.time.Instant;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** A queued or claimed run. Finished runs are deleted: the telemetry row is the record. */
public record CheckRun(int id, int checkId, UUID projectId, String checkType, String status, Instant scheduledFor,
        Instant expiresAt, @Nullable Instant claimedAt, String claimedBy, Instant createdAt) {
    /** A new queue row; the database assigns the id. */
    public static CheckRun queued(SyntheticCheck check, Instant scheduledFor, Instant expiresAt, Instant now) {
        return new CheckRun(0, check.id(), check.projectId(), check.checkType(), "queued", scheduledFor, expiresAt, null, "",
                now);
    }
}
