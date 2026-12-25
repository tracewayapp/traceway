package com.tracewayapp.traceway.models.metrics;

import java.time.Instant;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * A named set of filters of one dashboard page.
 *
 * @param ownerId whose personal filter it is; null when the members of the project share it
 * @param query the page's URL query string without the project, so applying a filter is the same as opening a link
 */
public record SavedFilter(int id, UUID projectId, @Nullable Integer ownerId, String page, String name, String query,
        @Nullable Integer createdBy, Instant createdAt, Instant updatedAt) {

    public boolean isShared() {
        return ownerId == null;
    }

    public SavedFilter edited(String newName, String newQuery, Instant now) {
        return new SavedFilter(id, projectId, ownerId, page, newName, newQuery, createdBy, createdAt, now);
    }

    public SavedFilter withId(int newId) {
        return new SavedFilter(newId, projectId, ownerId, page, name, query, createdBy, createdAt, updatedAt);
    }
}
