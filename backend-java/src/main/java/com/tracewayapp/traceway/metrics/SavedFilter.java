package com.tracewayapp.traceway.metrics;

import com.tracewayapp.traceway.json.Nullable;
import java.time.Instant;
import java.util.UUID;

/**
 * A named set of filters of one dashboard page, shared by the members of its project.
 *
 * @param query the page's URL query string without the project, so applying a filter is the same as opening a link
 */
public record SavedFilter(int id, UUID projectId, String page, String name, String query, Integer createdBy, Instant createdAt,
                          Instant updatedAt) {
    public record Listed(int id, UUID projectId, String page, String name, String query, Integer createdBy, Instant createdAt,
                         Instant updatedAt, @Nullable String createdByName) {}

    SavedFilter edited(String newName, String newQuery, Instant now) {
        return new SavedFilter(id, projectId, page, newName, newQuery, createdBy, createdAt, now);
    }

    SavedFilter withId(int newId) {
        return new SavedFilter(newId, projectId, page, name, query, createdBy, createdAt, updatedAt);
    }
}
