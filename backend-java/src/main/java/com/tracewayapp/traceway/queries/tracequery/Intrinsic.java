package com.tracewayapp.traceway.queries.tracequery;

import java.util.Map;

/** What a span, its trace, an event, a link or the instrumentation scope has by definition, written without a dot. */
enum Intrinsic {
    NAME, STATUS, STATUS_MESSAGE, KIND, DURATION, SPAN_ID, PARENT_ID, CHILD_COUNT,
    TRACE_ID, TRACE_DURATION, ROOT_NAME, ROOT_SERVICE,
    EVENT_NAME, EVENT_TIME_SINCE_START, LINK_TRACE_ID, LINK_SPAN_ID,
    SCOPE_NAME, SCOPE_VERSION,
    NESTED_SET_LEFT, NESTED_SET_RIGHT, NESTED_SET_PARENT;

    private static final Map<String, Intrinsic> BARE = Map.ofEntries(
        Map.entry("name", NAME), Map.entry("status", STATUS), Map.entry("statusMessage", STATUS_MESSAGE), Map.entry("kind", KIND),
        Map.entry("duration", DURATION), Map.entry("childCount", CHILD_COUNT), Map.entry("rootName", ROOT_NAME),
        Map.entry("rootServiceName", ROOT_SERVICE), Map.entry("traceDuration", TRACE_DURATION),
        Map.entry("nestedSetLeft", NESTED_SET_LEFT), Map.entry("nestedSetRight", NESTED_SET_RIGHT),
        Map.entry("nestedSetParent", NESTED_SET_PARENT));

    private static final Map<String, Map<String, Intrinsic>> SCOPED = Map.of(
        "span", Map.of("name", NAME, "status", STATUS, "statusMessage", STATUS_MESSAGE, "kind", KIND, "duration", DURATION,
            "id", SPAN_ID, "parentID", PARENT_ID, "childCount", CHILD_COUNT),
        "trace", Map.of("id", TRACE_ID, "duration", TRACE_DURATION, "rootName", ROOT_NAME, "rootService", ROOT_SERVICE),
        "event", Map.of("name", EVENT_NAME, "timeSinceStart", EVENT_TIME_SINCE_START),
        "link", Map.of("traceID", LINK_TRACE_ID, "spanID", LINK_SPAN_ID),
        "instrumentation", Map.of("name", SCOPE_NAME, "version", SCOPE_VERSION));

    /** The one written as {@code name}, null for an unknown name. */
    static Intrinsic bare(String name) {
        return BARE.get(name);
    }

    /** The one written as {@code scope:name}, null for an unknown name. */
    static Intrinsic scoped(String scope, String name) {
        return SCOPED.getOrDefault(scope, Map.of()).get(name);
    }

    static boolean isScope(String scope) {
        return SCOPED.containsKey(scope);
    }

    /** Whether it takes the whole trace to know the value. */
    boolean isOfTrace() {
        return switch (this) {
            case TRACE_DURATION, ROOT_NAME, ROOT_SERVICE, CHILD_COUNT, NESTED_SET_LEFT, NESTED_SET_RIGHT, NESTED_SET_PARENT -> true;
            default -> false;
        };
    }
}
