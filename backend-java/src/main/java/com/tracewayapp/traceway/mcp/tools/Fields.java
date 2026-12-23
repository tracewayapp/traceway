package com.tracewayapp.traceway.mcp.tools;

import com.fasterxml.jackson.annotation.JsonValue;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** The JSON body of a request to the API. */
final class Fields {
    /** The API sorts by column name and ignores a name it does not know, so these are never sent as the tools spell them. */
    private static final Map<String, String> COLUMNS = Map.of("p95", "p95_duration", "lastSeen", "last_seen",
            "firstSeen", "first_seen", "recordedAt", "recorded_at", "statusCode", "status_code", "startedAt", "started_at");

    private final Map<String, Object> values = new TreeMap<>();

    static Fields of(TimeRangeIn.Window window) {
        return new Fields().set("fromDate", window.from()).set("toDate", window.to());
    }

    static Fields of(TimeRangeIn.Window window, PageIn.Page page) {
        return of(window).set("pagination", page);
    }

    Fields set(String name, Object value) {
        values.put(name, value);
        return this;
    }

    /** Leaves the field out when it holds its type's zero value, as Go's {@code omitempty} does. */
    Fields setUnlessEmpty(String name, Object value) {
        boolean empty = switch (value) {
            case null -> true;
            case String text -> text.isEmpty();
            case Boolean flag -> !flag;
            case Long number -> number == 0;
            case Map<?, ?> map -> map.isEmpty();
            case List<?> list -> list.isEmpty();
            default -> false;
        };
        return empty ? this : set(name, value);
    }

    Fields orderBy(String field) {
        return set("orderBy", COLUMNS.getOrDefault(field, field));
    }

    @JsonValue
    Map<String, Object> values() {
        return values;
    }
}
