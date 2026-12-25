package com.tracewayapp.traceway.dto.synthetics;

import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.synthetics.CheckType;
import com.tracewayapp.traceway.models.synthetics.SyntheticCheck;
import com.tracewayapp.traceway.util.Strings;
import com.tracewayapp.traceway.validation.MaxBytes;
import com.tracewayapp.traceway.validation.OneOf;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import org.jspecify.annotations.Nullable;

/** A monitor to create, or what an existing one becomes. */
public record CheckRequest(
        @NotEmpty(message = "Name is required.")
        @MaxBytes(value = 200, message = "Name must be 200 characters or fewer.")
        String name,
        @OneOf(value = {CheckType.HTTP, CheckType.TCP, CheckType.BROWSER},
                message = "Check type must be one of: http, tcp, browser.")
        String checkType,
        @Min(value = 30, message = INTERVAL_OUT_OF_RANGE)
        @Max(value = 86400, message = INTERVAL_OUT_OF_RANGE)
        int intervalSeconds,
        @Min(value = 1, message = TIMEOUT_OUT_OF_RANGE)
        @Max(value = 120, message = TIMEOUT_OUT_OF_RANGE)
        int timeoutSeconds,
        @Min(value = 1, message = THRESHOLD_OUT_OF_RANGE)
        @Max(value = 10, message = THRESHOLD_OUT_OF_RANGE)
        int failureThreshold,
        @NotNull(message = "Check configuration is required.")
        @Nullable RawJson config,
        @Nullable Boolean enabled) {
    private static final String INTERVAL_OUT_OF_RANGE = "Interval must be between 30 seconds and 24 hours.";
    private static final String TIMEOUT_OUT_OF_RANGE = "Timeout must be between 1 and 120 seconds.";
    private static final String THRESHOLD_OUT_OF_RANGE = "Failure threshold must be between 1 and 10.";

    public CheckRequest {
        name = Strings.trimSpace(name);
    }

    /** As an edit of a monitor: its type is fixed, and a configuration that was left out stays as it is. */
    public CheckRequest forEditOf(SyntheticCheck saved) {
        return new CheckRequest(name, saved.checkType(), intervalSeconds, timeoutSeconds, failureThreshold,
                config == null ? saved.config() : config, enabled == null ? (Boolean) saved.enabled() : enabled);
    }
}
