package com.tracewayapp.traceway.dto.savedfilters;

import com.tracewayapp.traceway.models.metrics.SavedFilter;
import java.time.Instant;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** A named set of filters of a page; {@code ownerId} is null when the members of the project share it. */
public record SavedFilterResponse(int id, UUID projectId, @Nullable Integer ownerId, String page, String name,
        String query, @Nullable Integer createdBy, Instant createdAt, Instant updatedAt) {

    public static SavedFilterResponse of(SavedFilter filter) {
        return new SavedFilterResponse(filter.id(), filter.projectId(), filter.ownerId(), filter.page(),
                filter.name(), filter.query(), filter.createdBy(), filter.createdAt(), filter.updatedAt());
    }
}
