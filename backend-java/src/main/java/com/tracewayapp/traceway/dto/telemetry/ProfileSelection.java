package com.tracewayapp.traceway.dto.telemetry;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.tracewayapp.traceway.models.telemetry.search.ProfileFilter;
import com.tracewayapp.traceway.models.telemetry.search.ProfileRange;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * The samples a profile chart is drawn from.
 *
 * @param isGauge the type measures a moment, such as the memory in use: it is averaged, never added up over time
 * @param labels the values these labels have to have
 * @param appVersion empty for every version
 * @param serverName empty for every server
 */
public record ProfileSelection(
        @JsonUnwrapped Period period,
        String serviceName,
        String type,
        boolean isGauge,
        @Nullable Map<String, String> labels,
        String appVersion,
        String serverName) {
    public ProfileSelection {
        labels = labels == null ? Map.of() : labels;
    }

    public ProfileFilter toRead(UUID projectId) {
        return new ProfileFilter(new ProfileRange(period.window(projectId), serviceName, type), isGauge, labels,
                appVersion, serverName);
    }
}
