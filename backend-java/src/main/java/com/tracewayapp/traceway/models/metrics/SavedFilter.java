package com.tracewayapp.traceway.models.metrics;

import java.time.Instant;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * A named set of filters of one dashboard page, shared by the members of its project.
 *
 * @param query the page's URL query string without the project, so applying a filter is the same as opening a link
 */
public record SavedFilter(int id, UUID projectId, String page, String name, String query, @Nullable Integer createdBy,
        Instant createdAt, Instant updatedAt) {

    public SavedFilter edited(String newName, String newQuery, Instant now) {
        return new SavedFilter(id, projectId, page, newName, newQuery, createdBy, createdAt, now);
    }

    public SavedFilter withId(int newId) {
        return new SavedFilter(newId, projectId, page, name, query, createdBy, createdAt, updatedAt);
    }
}
