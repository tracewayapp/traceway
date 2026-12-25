package com.tracewayapp.traceway.services.rollup;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.query.text.ByteText;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/** One line per step, {@code metric rollup repair: <event> key=value ...}, with the pairs as attributes of the exported record. */
final class RepairLog {
    private static final Pattern NEEDS_QUOTES = Pattern.compile("[ \t\n\"]");

    private RepairLog() {}

    static void info(String event, Object... pairs) {
        write("", event, pairs);
    }

    static void warning(String event, Object... pairs) {
        write("WARNING: ", event, pairs);
    }

    private static void write(String severity, String event, Object... pairs) {
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("rollup_repair.event", event);
        StringBuilder line = new StringBuilder(severity).append("metric rollup repair: ").append(event);
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            String value = String.valueOf(pairs[i + 1]);
            fields.put("rollup_repair." + pairs[i], value);
            line.append(' ').append(pairs[i]).append('=').append(NEEDS_QUOTES.matcher(value).find() ? ByteText.quote(value) : value);
        }
        Log.event(fields, "%s", line);
    }
}
