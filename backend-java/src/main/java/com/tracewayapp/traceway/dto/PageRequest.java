package com.tracewayapp.traceway.dto;

import com.tracewayapp.traceway.models.telemetry.Page;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

/**
 * The page of a list to answer. In a body it is {@code @NotNull @Valid PageRequest pagination}; as the parameter of a handler
 * it comes from {@code ?page=} and {@code ?pageSize=}.
 */
public record PageRequest(@Min(1) long page, @Min(1) @Max(MAX_SIZE) int pageSize) {
    public static final int MAX_SIZE = 100;

    /** The page as a repository reads it. */
    public Page.Request toPage() {
        return new Page.Request(page, pageSize);
    }

    public long offset() {
        return (page - 1) * pageSize;
    }
}
