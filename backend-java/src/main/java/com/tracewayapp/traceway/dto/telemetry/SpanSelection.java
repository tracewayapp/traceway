package com.tracewayapp.traceway.dto.telemetry;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.tracewayapp.traceway.json.IntSize;
import com.tracewayapp.traceway.models.telemetry.search.SpanField;
import com.tracewayapp.traceway.models.telemetry.search.SpanSearch;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Which spans a search or a chart is about. Empty text, null and 0 do not narrow. An operator beside a field is one of
 * {@link FieldFilter#op}, and {@code =} when it is left out.
 *
 * @param name a part of the name
 * @param fieldFilters further conditions on the built-in fields
 */
public record SpanSelection(
        @JsonUnwrapped Period period,
        String serviceName,
        String serviceOp,
        String name,
        String traceId,
        String traceIdOp,
        @IntSize(IntSize.Type.INT32) @Nullable Integer kind,
        String kindOp,
        @IntSize(IntSize.Type.INT32) @Nullable Integer status,
        String statusOp,
        double minDurationMs,
        double maxDurationMs,
        @Nullable List<@Nullable FieldFilter> fieldFilters,
        @Nullable List<SpanSearch.@Nullable Attribute> attributeFilters) {
    /** The conditions that have a place of their own; a field that does not narrow stands without a value. */
    public List<FieldFilter> ownFields() {
        return List.of(new FieldFilter(SpanField.SERVICE.key(), serviceOp, serviceName),
                new FieldFilter(SpanField.TRACE.key(), traceIdOp, traceId),
                new FieldFilter(SpanField.KIND.key(), kindOp, kind == null ? "" : kind.toString()),
                new FieldFilter(SpanField.STATUS.key(), statusOp, status == null ? "" : status.toString()));
    }
}
