package com.tracewayapp.traceway.services.telemetry;

import com.tracewayapp.traceway.dto.telemetry.LogSelection;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.telemetry.search.FieldCondition;
import com.tracewayapp.traceway.models.telemetry.search.FieldOperator;
import com.tracewayapp.traceway.models.telemetry.search.LogField;
import com.tracewayapp.traceway.models.telemetry.search.LogSearch;
import com.tracewayapp.traceway.repositories.telemetry.LogHistogram;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

/** Reads which logs a request selects. */
public final class LogSearches {
    static final String BODY = "body";

    private LogSearches() {}

    /** @throws ApiException when a filter makes no sense, or too little narrows a search for text */
    public static LogSearch of(List<UUID> projects, LogSelection selection) {
        List<FieldCondition<LogField>> own = FieldFilters.own(LogField.values(), selection.ownFields(),
                LogSearches::invalidOperator);
        own.replaceAll(condition -> withTraceId(condition, "invalid traceId"));
        String filterRefusal = "invalid log field filter";
        List<FieldCondition<LogField>> further = FieldFilters.further(LogField.values(), selection.fieldFilters(),
                () -> ApiException.badRequest(filterRefusal), condition -> withTraceId(condition, filterRefusal));
        String traceId = own.stream().filter(condition -> condition.selects(LogField.TRACE))
                .map(condition -> (String) condition.value()).findFirst().orElse("");
        List<FieldCondition<LogField>> fields = Stream.concat(
                own.stream().filter(condition -> !condition.selects(LogField.TRACE)), further.stream()).toList();
        String searchType = selection.searchType().isEmpty() ? BODY : selection.searchType();
        boolean isNarrowed = selection.minSeverity() > 0 || !traceId.isEmpty()
                || fields.stream().anyMatch(condition -> condition.operator() == FieldOperator.IS)
                || selection.attributeFilters() != null && !selection.attributeFilters().isEmpty();
        // Without another selector a search for text reads every body of the range.
        if (!selection.search().isEmpty() && searchType.equals(BODY) && !isNarrowed
                && Duration.between(selection.period().from(), selection.period().to())
                        .compareTo(LogHistogram.UNSCOPED_BODY_SEARCH) > 0) {
            throw ApiException.invalid("Body search over more than 24 hours requires a filter (service, severity, trace, or"
                    + " attribute). Narrow the time range or add a filter to continue.");
        }
        List<LogSearch.Attribute> attributes = selection.attributeFilters() == null ? List.of()
                : selection.attributeFilters().stream()
                        .filter(attribute -> attribute != null && !attribute.key().isEmpty() && !attribute.scope().isEmpty())
                        .toList();
        return new LogSearch(projects, selection.period().from(), selection.period().to(), selection.search(), searchType,
                selection.minSeverity(), traceId, fields, attributes);
    }

    static ApiException invalidOperator() {
        return ApiException.badRequest("invalid log field operator");
    }

    private static FieldCondition<LogField> withTraceId(FieldCondition<LogField> condition, String refusal) {
        if (condition.field() != LogField.TRACE) {
            return condition;
        }
        String traceId = OtelIds.normalize((String) condition.value());
        if (!OtelIds.isTrace(traceId)) {
            throw ApiException.badRequest(refusal);
        }
        return condition.withValue(traceId);
    }
}
