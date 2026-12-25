package com.tracewayapp.traceway.dto.metrics;

import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import java.time.Instant;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/** The distribution whose worst values are wanted. */
public record MetricExemplarsRequest(@NotEmpty String name, @NotNull Instant from, @NotNull Instant to,
        @Nullable Map<String, String> tagFilters) {}
