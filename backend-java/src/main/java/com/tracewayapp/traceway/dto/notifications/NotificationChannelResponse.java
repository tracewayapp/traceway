package com.tracewayapp.traceway.dto.notifications;

import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.notifications.NotificationChannel;
import java.time.Instant;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** Where the alerts of a project can go. */
public record NotificationChannelResponse(int id, UUID projectId, String name, String channelType, RawJson config,
        boolean enabled, @Nullable Integer createdBy, Instant createdAt, Instant updatedAt) {

    public static NotificationChannelResponse of(NotificationChannel channel) {
        return new NotificationChannelResponse(channel.id(), channel.projectId(), channel.name(), channel.channelType(),
                channel.config(), channel.enabled(), channel.createdBy(), channel.createdAt(), channel.updatedAt());
    }
}
