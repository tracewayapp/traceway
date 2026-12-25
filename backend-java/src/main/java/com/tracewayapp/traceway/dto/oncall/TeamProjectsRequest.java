package com.tracewayapp.traceway.dto.oncall;

import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** The projects a team owns. */
public record TeamProjectsRequest(@Nullable List<@Nullable UUID> projectIds) {
    public TeamProjectsRequest {
        projectIds = projectIds == null ? List.of() : projectIds;
    }
}
