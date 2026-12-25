package com.tracewayapp.traceway.dto.telemetry;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.tracewayapp.traceway.json.IntSize;
import com.tracewayapp.traceway.models.telemetry.search.LogField;
import com.tracewayapp.traceway.models.telemetry.search.LogSearch;
import java.util.List;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;

/**
 * Which logs a list or a chart is about. Empty text and 0 do not narrow. An operator beside a field is one of
 * {@link FieldFilter#op}, and {@code =} when it is left out.
 *
 * @param searchType what {@code search} looks in: {@code service}, {@code trace}, or the body
 * @param fieldFilters further conditions on the built-in fields
 * @param wholeTrace also reads the other projects of the organization
 * @param distributedTraceId an older name of {@code traceId} that is refused, as is {@code excludeTraceId}
 */
public record LogSelection(
        @JsonUnwrapped Period period,
        String search,
        String searchType,
        @IntSize(IntSize.Type.UINT8) int minSeverity,
        String serviceName,
        String serviceOp,
        String traceId,
        String traceIdOp,
        boolean wholeTrace,
        String spanId,
        String spanIdOp,
        String scopeName,
        String scopeOp,
        String body,
        String bodyOp,
        @Nullable List<@Nullable FieldFilter> fieldFilters,
        @Nullable List<LogSearch.@Nullable Attribute> attributeFilters,
        @Nullable JsonNode distributedTraceId,
        @Nullable JsonNode excludeTraceId) {
    /** The conditions that have a place of their own; a field that does not narrow stands without a value. */
    public List<FieldFilter> ownFields() {
        return List.of(new FieldFilter(LogField.SERVICE.key(), serviceOp, serviceName),
                new FieldFilter(LogField.SCOPE.key(), scopeOp, scopeName), new FieldFilter(LogField.TRACE.key(), traceIdOp, traceId),
                new FieldFilter(LogField.SPAN.key(), spanIdOp, spanId), new FieldFilter(LogField.BODY.key(), bodyOp, body));
    }
}
