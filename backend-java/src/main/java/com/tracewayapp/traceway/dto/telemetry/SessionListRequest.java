package com.tracewayapp.traceway.dto.telemetry;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.tracewayapp.traceway.models.telemetry.search.AttributeFilter;
import com.tracewayapp.traceway.models.telemetry.search.FilterSuggestion;
import com.tracewayapp.traceway.validation.MaxBytes;
import jakarta.validation.Valid;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * The sessions of a project.
 *
 * @param triggerId narrows the list to those a trigger recorded, empty for all
 * @param ruleId narrows it to those a trigger of that Data Collection rule recorded, 0 for all
 */
public record SessionListRequest(
        @Valid @JsonUnwrapped ListRequest list,
        @Nullable FilterSuggestion suggest,
        @Nullable List<AttributeFilter> attributeFilters,
        @MaxBytes(value = 64, message = "Invalid trigger ID") String triggerId,
        long ruleId) {}
