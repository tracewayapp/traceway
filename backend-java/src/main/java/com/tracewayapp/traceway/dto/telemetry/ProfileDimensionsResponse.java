package com.tracewayapp.traceway.dto.telemetry;

import com.tracewayapp.traceway.models.telemetry.ProfileDimensions;
import java.util.List;

/** The versions and servers a profile can be narrowed to. */
public record ProfileDimensionsResponse(List<String> appVersions, List<String> serverNames) {
    public static ProfileDimensionsResponse of(ProfileDimensions dimensions) {
        return new ProfileDimensionsResponse(dimensions.appVersions(), dimensions.serverNames());
    }
}
