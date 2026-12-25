package com.tracewayapp.traceway.services.telemetry;

import com.tracewayapp.traceway.dto.telemetry.Period;
import com.tracewayapp.traceway.dto.telemetry.SpanSelection;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.telemetry.search.FieldCondition;
import com.tracewayapp.traceway.models.telemetry.search.SpanField;
import com.tracewayapp.traceway.models.telemetry.search.SpanSearch;
import com.tracewayapp.traceway.util.Strings;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

/** Reads which spans a request selects. */
public final class SpanSearches {
    /** A search reads every span of the project in the range, and there is no larger table. */
    public static final Duration MAX_RANGE = Duration.ofDays(31).plusMinutes(5);
    private static final int MAX_KEY_BYTES = 256;
    private static final int MAX_KIND = 5;
    private static final int MAX_STATUS = 2;

    private SpanSearches() {}

    static SpanSearch of(UUID projectId, SpanSelection selection) {
        Period period = selection.period();
        List<FieldCondition<SpanField>> own = FieldFilters.own(SpanField.values(), selection.ownFields(),
                () -> ApiException.invalid("Invalid span field operator."));
        own.removeIf(condition -> condition.field() == SpanField.TRACE && isNoTrace((String) condition.value()));
        require(!period.from().equals(Period.UNSET) && !period.to().equals(Period.UNSET), "A time range is required.");
        require(!period.isReversed(), "The time range ends before it starts.");
        require(Duration.between(period.from(), period.to()).compareTo(MAX_RANGE) <= 0,
                "Span search covers at most 31 days. Narrow the time range.");
        own.replaceAll(SpanSearches::withValue);
        List<SpanSearch.Attribute> attributes = selection.attributeFilters() == null ? List.of() : selection.attributeFilters();
        require(attributes.size() <= SpanSearch.MAX_ATTRIBUTES, "Too many attribute filters.");
        DurationLimits durations = DurationLimits.ofMillis(selection.minDurationMs(), selection.maxDurationMs());
        List<FieldCondition<SpanField>> further = FieldFilters.further(SpanField.values(), selection.fieldFilters(),
                () -> ApiException.invalid("Invalid span field filter."), SpanSearches::withValue);
        attributes = attributes.stream().filter(attribute -> attribute != null && !attribute.key().isEmpty()).toList();
        for (SpanSearch.Attribute attribute : attributes) {
            requireKey(attribute.key());
            // A ClickHouse map answers '' for a key it lacks: an empty value would match every span without the attribute there.
            require(attribute.exists() || !attribute.value().isEmpty(),
                    "An attribute filter needs a value. To find spans without an attribute, filter on the key not existing.");
        }
        String traceId = own.stream().filter(condition -> condition.selects(SpanField.TRACE))
                .map(condition -> (String) condition.value()).findFirst().orElse("");
        List<FieldCondition<SpanField>> fields = Stream.concat(
                own.stream().filter(condition -> !condition.selects(SpanField.TRACE)), further.stream()).toList();
        return new SpanSearch(projectId, period.from(), period.to(), selection.name(), traceId, durations.min(), durations.max(),
                fields, attributes);
    }

    /** The value as the column stores it. */
    private static FieldCondition<SpanField> withValue(FieldCondition<SpanField> condition) {
        String value = (String) condition.value();
        return switch (condition.field()) {
            case SERVICE -> condition;
            case TRACE -> condition.withValue(traceId(value));
            case KIND -> condition.withValue(number(value, MAX_KIND));
            case STATUS -> condition.withValue(number(value, MAX_STATUS));
        };
    }

    /** Nothing but blanks and dashes is no trace ID. */
    private static boolean isNoTrace(String value) {
        return OtelIds.normalize(value).isEmpty();
    }

    /** Empty when none is given. */
    public static String optionalTraceId(String value) {
        return isNoTrace(value) ? "" : traceId(value);
    }

    private static String traceId(String value) {
        String traceId = OtelIds.normalize(value);
        require(OtelIds.isTrace(traceId), "A trace ID is 32 hexadecimal characters.");
        return traceId;
    }

    private static int number(String value, int highest) {
        int number;
        try {
            number = Integer.parseInt(value);
        } catch (NumberFormatException e) {
            number = -1;
        }
        require(number >= 0 && number <= highest, "Unknown span kind or status.");
        return number;
    }

    /** The JSON paths of SQLite and DuckDB cannot quote these. */
    static void requireKey(String key) {
        require(!key.contains("\"") && !key.contains("\\") && Strings.utf8Length(key) <= MAX_KEY_BYTES,
                "Attribute keys cannot contain quotes or backslashes.");
    }

    private static void require(boolean holds, String message) {
        if (!holds) {
            throw ApiException.invalid(message);
        }
    }
}
