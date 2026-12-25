package com.tracewayapp.traceway.dto.setup;

import com.tracewayapp.traceway.util.Strings;

/** How the variables get to where the project runs. */
public record PlannedDeployment(String platform, String instructions) {
    PlannedDeployment trimmed() {
        return new PlannedDeployment(Strings.trimSpace(platform), Strings.trimSpace(instructions));
    }
}
