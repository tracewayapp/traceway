package com.tracewayapp.traceway.models.oncall;

import java.time.Instant;
import org.jspecify.annotations.Nullable;

/** One message of a page to one person or channel. {@code ackTokenHash} is of the token in its link, {@code ""} without one. */
public record PageNotification(int id, int pageId, int level, int iteration, @Nullable Integer userId, String targetDesc,
        String methodType, String status, String errorMsg, @Nullable Instant scheduledFor, String ackTokenHash, Instant createdAt,
        @Nullable Instant sentAt) {}
