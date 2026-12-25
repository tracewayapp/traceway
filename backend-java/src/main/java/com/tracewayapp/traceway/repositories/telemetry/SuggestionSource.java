package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.models.telemetry.search.LogField;
import java.util.List;
import java.util.Map;

/**
 * What a list offers to filter by.
 *
 * @param columns the built-in fields whose values can be offered, by the names the filters use
 */
public record SuggestionSource(Map<String, String> columns, List<Attributes> attributes) {
    /** @param prefix what the filters write in front of the keys of this column */
    public record Attributes(String column, String prefix) {}

    public static final SuggestionSource LOGS = new SuggestionSource(
            Map.of(LogField.SERVICE.key(), "service_name", LogField.SCOPE.key(), "scope_name", LogField.TRACE.key(), "trace_id",
                    LogField.SPAN.key(), "span_id"),
            List.of(new Attributes("log_attributes", "log."), new Attributes("resource_attributes", "resource."),
                    new Attributes("scope_attributes", "scope.")));
    public static final SuggestionSource SPANS = new SuggestionSource(Map.of("service", "service_name", "traceId", "trace_id"),
            List.of(new Attributes("span_attributes", "")));

    public static SuggestionSource ofAttributes(String column) {
        return new SuggestionSource(Map.of(), List.of(new Attributes(column, "")));
    }
}
