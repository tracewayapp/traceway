package com.tracewayapp.traceway.dto.telemetry;

import com.tracewayapp.traceway.dto.PageRequest;
import org.jspecify.annotations.Nullable;

/** Which occurrences of an issue its page shows. */
public record IssueOccurrencesRequest(@Nullable PageRequest pagination) {
    private static final PageRequest FIRST = new PageRequest(1, 20);

    /** The page asked for, or the first one when that is missing or not valid. */
    public PageRequest pageOrFirst() {
        return pagination == null || pagination.page() < 1 || pagination.pageSize() < 1
                || pagination.pageSize() > PageRequest.MAX_SIZE ? FIRST : pagination;
    }
}
