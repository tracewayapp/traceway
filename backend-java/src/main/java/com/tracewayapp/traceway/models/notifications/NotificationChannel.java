package com.tracewayapp.traceway.models.notifications;

import com.tracewayapp.traceway.json.RawJson;
import java.time.Instant;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** A way out for the alerts of a project. {@code config} is what the adapter of its type needs and can hold secrets. */
public record NotificationChannel(int id, UUID projectId, String name, String channelType, RawJson config,
                                  boolean enabled, @Nullable Integer createdBy, Instant createdAt, Instant updatedAt) {
    /** The type that opens a page of an escalation policy instead of sending something itself. */
    public static final String ESCALATION = "escalation";

    public static NotificationChannel created(UUID projectId, String name, String channelType, RawJson config, boolean enabled,
            int createdBy) {
        Instant now = Instant.now();
        return new NotificationChannel(0, projectId, name, channelType, config, enabled, createdBy, now, now);
    }

    public NotificationChannel withId(int id) {
        return new NotificationChannel(id, projectId, name, channelType, config, enabled, createdBy, createdAt, updatedAt);
    }

    public NotificationChannel edited(String name, String channelType, RawJson config, boolean enabled) {
        return new NotificationChannel(id, projectId, name, channelType, config, enabled, createdBy, createdAt, Instant.now());
    }

    public boolean opensPages() {
        return channelType.equals(ESCALATION);
    }
}
