package com.tracewayapp.traceway.dto.telemetry;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.tracewayapp.traceway.dto.PageRequest;
import com.tracewayapp.traceway.models.telemetry.search.FilterSuggestion;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.jspecify.annotations.Nullable;

/** Searches every span of a project. */
public record SpanSearchRequest(
        @JsonUnwrapped SpanSelection selection,
        @Nullable FilterSuggestion suggest,
        String orderBy,
        @NotNull @Valid PageRequest pagination) {}
