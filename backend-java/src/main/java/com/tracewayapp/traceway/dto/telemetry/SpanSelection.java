package com.tracewayapp.traceway.dto.telemetry;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.tracewayapp.traceway.json.IntSize;
import com.tracewayapp.traceway.models.telemetry.search.SpanSearch;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Which spans a search or a chart is about. Empty text, null and 0 do not narrow.
 *
 * @param name a part of the name
 */
public record SpanSelection(
        @JsonUnwrapped Period period,
        String serviceName,
        String name,
        String traceId,
        @IntSize(IntSize.Type.INT32) @Nullable Integer kind,
        @IntSize(IntSize.Type.INT32) @Nullable Integer status,
        double minDurationMs,
        double maxDurationMs,
        @Nullable List<SpanSearch.@Nullable Attribute> attributeFilters) {}
