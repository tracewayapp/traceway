package com.tracewayapp.traceway.dto.notifications;

import com.tracewayapp.traceway.models.notifications.NotificationChannel;
import java.util.List;

/** The channels of a project, the newest first. */
public record NotificationChannelListResponse(List<NotificationChannelResponse> channels) {
    public static NotificationChannelListResponse of(List<NotificationChannel> channels) {
        return new NotificationChannelListResponse(channels.stream().map(NotificationChannelResponse::of).toList());
    }
}
