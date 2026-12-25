package com.tracewayapp.traceway.dto.savedfilters;

import com.tracewayapp.traceway.models.metrics.SavedFilterWithCreator;
import java.time.Instant;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** A saved filter in the menu of its page, which names who saved it. */
public record SavedFilterListItem(int id, UUID projectId, @Nullable Integer ownerId, String page, String name,
        String query, @Nullable Integer createdBy, Instant createdAt, Instant updatedAt, @Nullable String createdByName) {

    static SavedFilterListItem of(SavedFilterWithCreator filter) {
        return new SavedFilterListItem(filter.id(), filter.projectId(), filter.ownerId(), filter.page(),
                filter.name(), filter.query(), filter.createdBy(), filter.createdAt(), filter.updatedAt(), filter.createdByName());
    }
}
