package com.tracewayapp.traceway.dto.oncall;

import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.validation.MaxBytes;
import jakarta.validation.constraints.NotEmpty;
import org.jspecify.annotations.Nullable;

/**
 * A schedule to create, or what an existing one becomes.
 *
 * @param timezone {@code ""} for the organization's
 */
public record ScheduleRequest(
        int teamId,
        @NotEmpty(message = "A schedule name is required.")
        @MaxBytes(value = 100, message = "The schedule name can be at most 100 characters.")
        String name,
        String description,
        String timezone,
        @Nullable RawJson definition) {}
