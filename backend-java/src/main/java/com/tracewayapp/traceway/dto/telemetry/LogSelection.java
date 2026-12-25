package com.tracewayapp.traceway.dto.telemetry;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.tracewayapp.traceway.json.IntSize;
import com.tracewayapp.traceway.models.telemetry.search.LogSearch;
import java.util.List;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;

/**
 * Which logs a list or a chart is about. Empty text and 0 do not narrow.
 *
 * @param searchType what {@code search} looks in: {@code service}, {@code trace}, or the body
 * @param wholeTrace also reads the other projects of the organization
 * @param distributedTraceId an older name of {@code traceId} that is refused, as is {@code excludeTraceId}
 */
public record LogSelection(
        @JsonUnwrapped Period period,
        String search,
        String searchType,
        @IntSize(IntSize.Type.UINT8) int minSeverity,
        String serviceName,
        String traceId,
        boolean wholeTrace,
        String spanId,
        String scopeName,
        String body,
        @Nullable List<LogSearch.@Nullable Attribute> attributeFilters,
        @Nullable JsonNode distributedTraceId,
        @Nullable JsonNode excludeTraceId) {}
