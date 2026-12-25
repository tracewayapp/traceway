package com.tracewayapp.traceway.dto.notifications;

import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.util.Strings;
import com.tracewayapp.traceway.validation.MaxBytes;
import com.tracewayapp.traceway.validation.OneOf;
import jakarta.validation.constraints.NotEmpty;
import org.jspecify.annotations.Nullable;

/** A channel to create, or what an existing one becomes. What {@code config} holds depends on the type. */
public record NotificationChannelRequest(
        @NotEmpty(message = "Name is required.")
        @MaxBytes(value = 200, message = "Name must be 200 characters or fewer.")
        String name,
        @Nullable Boolean enabled,
        @OneOf(value = {"email", "webhook", "slack", "github", "pushover", "telegram", "escalation"},
                message = "Channel type must be one of: email, webhook, slack, github, pushover, telegram, escalation.")
        String channelType,
        @Nullable RawJson config) {

    public NotificationChannelRequest {
        name = Strings.trimSpace(name);
    }
}
