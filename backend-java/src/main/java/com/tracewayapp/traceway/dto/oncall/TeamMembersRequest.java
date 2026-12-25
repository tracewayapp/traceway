package com.tracewayapp.traceway.dto.oncall;

import java.util.List;
import org.jspecify.annotations.Nullable;

/** The members of a team, in their order. */
public record TeamMembersRequest(@Nullable List<@Nullable Integer> userIds) {
    public TeamMembersRequest {
        userIds = userIds == null ? List.of() : userIds;
    }
}
