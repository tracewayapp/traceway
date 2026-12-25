package com.tracewayapp.traceway.repositories.telemetry;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The dimensions of client metrics that have a column of their own in ClickHouse; every other one is in the {@code tags} map.
 * The embedded stores keep all of them in one JSON object.
 */
public final class HistogramDimensions {
    private static final Map<String, String> COLUMN_BY_KEY = Map.ofEntries(
            Map.entry("service.version", "release"),
            Map.entry("deployment.environment.name", "env"),
            Map.entry("os.name", "os"),
            Map.entry("os.major", "os_major"),
            Map.entry("browser.name", "client"),
            Map.entry("browser.major", "client_major"),
            Map.entry("device.form_factor", "form_factor"),
            Map.entry("device.class", "device_class"),
            Map.entry("network.type", "network"),
            Map.entry("country", "country"),
            Map.entry("url.path", "view"));
    private static final Map<String, String> KEY_BY_COLUMN = new HashMap<>();

    static {
        COLUMN_BY_KEY.forEach((key, column) -> KEY_BY_COLUMN.put(column, key));
    }

    /** In the order of the sorting key. */
    public static final List<String> COLUMNS = List.of("release", "env", "os", "os_major", "client", "client_major",
            "form_factor", "device_class", "network", "country", "view");

    private HistogramDimensions() {}

    /** Null for a dimension in the tags. */
    public static String column(String key) {
        return COLUMN_BY_KEY.get(key);
    }

    public static String key(String column) {
        return KEY_BY_COLUMN.get(column);
    }

    /** What goes into the tags. */
    public static Map<String, String> tags(Map<String, String> dims) {
        Map<String, String> tags = new TreeMap<>(dims == null ? Map.of() : dims);
        tags.keySet().removeAll(COLUMN_BY_KEY.keySet());
        return tags;
    }

    /** Puts a row's dimensions back together; empty values are left out. */
    public static Map<String, String> join(List<String> columns, Map<String, String> tags) {
        Map<String, String> dims = new TreeMap<>(tags == null ? Map.of() : tags);
        for (int i = 0; i < columns.size(); i++) {
            dims.put(key(COLUMNS.get(i)), columns.get(i));
        }
        dims.values().removeIf(String::isEmpty);
        return dims;
    }
}
