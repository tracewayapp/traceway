package com.tracewayapp.traceway.services.telemetry;

import com.tracewayapp.traceway.models.telemetry.search.AttributeFilter;
import java.util.List;
import org.jspecify.annotations.Nullable;

/** The attribute filters of a request. */
final class AttributeFilters {
    private AttributeFilters() {}

    /** Leaves out the rows of the filter editor nobody filled in. */
    static List<AttributeFilter> withKeys(@Nullable List<AttributeFilter> filters) {
        return filters == null ? List.of() : filters.stream().filter(filter -> !filter.key().isEmpty()).toList();
    }
}
