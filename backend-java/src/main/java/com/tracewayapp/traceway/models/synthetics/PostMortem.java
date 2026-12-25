package com.tracewayapp.traceway.models.synthetics;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** An internal write-up of an incident. {@code content_md} is markdown. */
public record PostMortem(int id, int organizationId, @Nullable UUID projectId, @Nullable Integer incidentId, String title,
        String contentMd, List<String> tags, @Nullable Integer createdBy, @Nullable Integer updatedBy, Instant createdAt,
        Instant updatedAt) {
    public PostMortem withId(int newId) {
        return new PostMortem(newId, organizationId, projectId, incidentId, title, contentMd, tags, createdBy, updatedBy,
                createdAt, updatedAt);
    }

    /** The document with its authors' names. */
    public record Detail(int id, int organizationId, @Nullable UUID projectId, @Nullable Integer incidentId, String title,
            String contentMd, List<String> tags, @Nullable Integer createdBy, @Nullable Integer updatedBy, Instant createdAt,
            Instant updatedAt, @Nullable String createdByName, @Nullable String updatedByName) {}

    /** A list row: everything but the document. */
    public record ListItem(int id, int organizationId, @Nullable UUID projectId, @Nullable Integer incidentId, String title,
            List<String> tags, @Nullable Integer createdBy, @Nullable Integer updatedBy, Instant createdAt, Instant updatedAt,
            @Nullable String createdByName, @Nullable String updatedByName) {}

    /** Which document belongs to which incident. */
    public record Ref(int id, Integer incidentId) {}

    /** A line of the edit log. {@code changes} names the edited fields. */
    public record Event(int id, int postMortemId, @Nullable Integer userId, String action, List<String> changes,
            Instant createdAt) {
        public static final String CREATED = "created";
        public static final String UPDATED = "updated";
    }

    public record EventItem(int id, int postMortemId, @Nullable Integer userId, String action, List<String> changes,
            Instant createdAt, @Nullable String userName) {}
}
