package com.tracewayapp.traceway.dto.savedfilters;

import com.tracewayapp.traceway.models.metrics.SavedFilterWithCreator;
import java.util.List;

/** The saved filters of a page, by name. */
public record SavedFilterListResponse(List<SavedFilterListItem> data) {
    public static SavedFilterListResponse of(List<SavedFilterWithCreator> filters) {
        return new SavedFilterListResponse(filters.stream().map(SavedFilterListItem::of).toList());
    }
}
