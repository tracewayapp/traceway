package com.tracewayapp.traceway.dto.slo;

import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.util.Strings;
import com.tracewayapp.traceway.validation.MaxBytes;
import com.tracewayapp.traceway.validation.OneOf;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotEmpty;
import org.jspecify.annotations.Nullable;

/** An objective to create, or what an existing one becomes. */
public record SloRequest(
        @NotEmpty(message = "Name is required.")
        @MaxBytes(value = 200, message = "Name must be 200 characters or fewer.")
        String name,
        @MaxBytes(value = 2000, message = "Description must be 2000 characters or fewer.")
        String description,
        String sliKind,
        @Nullable RawJson sliConfig,
        @DecimalMin(value = "0", inclusive = false, message = OUT_OF_RANGE)
        @DecimalMax(value = "100", inclusive = false, message = OUT_OF_RANGE)
        double targetPercent,
        @OneOf(value = {"7", "30", "90"}, message = "Window must be 7, 30 or 90 days.")
        int windowDays,
        int bucketMinutes,
        @Nullable Boolean enabled) {
    private static final String OUT_OF_RANGE = "Target must be above 0 and below 100 percent.";

    public SloRequest {
        name = Strings.trimSpace(name);
        description = Strings.trimSpace(description);
    }
}
