package com.tracewayapp.traceway.dto.oncall;

import java.util.List;
import org.jspecify.annotations.Nullable;

/** How a user wants to be reached for urgent pages and for the others. A step's position is its place in the list. */
public record PersonalRulesRequest(@Nullable List<@Nullable Step> high, @Nullable List<@Nullable Step> low) {
    public record Step(int contactMethodId, int delayMinutes) {}

    public PersonalRulesRequest {
        high = high == null ? List.of() : high;
        low = low == null ? List.of() : low;
    }
}
