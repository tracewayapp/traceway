package com.tracewayapp.traceway.repositories.telemetry;

import java.util.List;
import java.util.Map;

/** How the series of a grouped metric are named: the values of the grouping tags. */
public final class MetricGroups {
    public static final String ALL = "__all__";
    public static final String EMPTY = "(empty)";
    /** Joins the values of several tags. A control character, so no value can be mistaken for a boundary. */
    public static final String SEPARATOR = "\u001f";

    private MetricGroups() {}

    public static String key(Map<String, String> tags, List<String> groupBy) {
        return key(groupBy.stream().map(tag -> tags.getOrDefault(tag, "")).toList());
    }

    /** @param values one of each grouping tag, empty for a series without it */
    public static String key(List<String> values) {
        if (values.isEmpty()) {
            return ALL;
        }
        String key = String.join(SEPARATOR, values);
        return key.isEmpty() ? EMPTY : key;
    }
}
