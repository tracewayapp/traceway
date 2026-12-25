package com.tracewayapp.traceway.dto.dashboards;

import com.tracewayapp.traceway.validation.OneOf;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

/** How much room a starred widget takes on the home page. */
public record HomeLayoutRequest(
        @Min(value = 1, message = WIDTH)
        @Max(value = 3, message = WIDTH)
        int colSpan,
        @OneOf(value = {"sm", "md", "lg"}, message = "Height must be one of: sm, md, lg.")
        String size) {
    private static final String WIDTH = "Width must be between 1 and 3 columns.";
}
