package com.tracewayapp.traceway.services.overview;

import com.tracewayapp.traceway.error.ApiException;
import java.time.Instant;
import org.jspecify.annotations.Nullable;

/** The rule for the time ranges of the overview lists. */
final class OverviewRange {
    private OverviewRange() {}

    /** An end may be open. */
    static void requireOrder(@Nullable Instant from, @Nullable Instant to) {
        if (from != null && to != null && to.isBefore(from)) {
            throw ApiException.invalid("The end of the range must not be before its start");
        }
    }
}
