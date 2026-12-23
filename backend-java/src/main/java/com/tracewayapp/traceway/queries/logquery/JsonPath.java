package com.tracewayapp.traceway.queries.logquery;

import com.tracewayapp.traceway.queries.text.GoStrings;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** The field expression of {@code | json label="expr"}: dotted keys, {@code ["quoted keys"]} and {@code [indexes]}. */
record JsonPath(List<Object> steps) {
    /** Stands for a field that is not there, as null is a value. */
    static final Object MISSING = new Object();

    /** Throws {@link IllegalArgumentException} with what is wrong. */
    static JsonPath parse(String text) {
        List<Object> steps = new ArrayList<>();
        int i = 0;
        while (i < text.length()) {
            char c = text.charAt(i);
            if (c == '.') {
                i++;
            } else if (c == '[' && i + 1 < text.length() && text.charAt(i + 1) == '"') {
                int end = LogLexer.endOfQuoted(text, i + 1);
                String key = end < 0 ? null : GoStrings.unquote(text.substring(i + 1, end));
                if (key == null || end >= text.length() || text.charAt(end) != ']') {
                    throw new IllegalArgumentException("invalid quoted key");
                }
                steps.add(key);
                i = end + 1;
            } else if (c == '[') {
                int end = text.indexOf(']', i);
                if (end < 0) {
                    throw new IllegalArgumentException("unclosed [");
                }
                String written = text.substring(i + 1, end);
                Long index = GoStrings.tryParseLong(written);
                if (index == null || index < 0) {
                    throw new IllegalArgumentException("invalid index [" + written + "]");
                }
                steps.add((int) Math.min(index, Integer.MAX_VALUE));
                i = end + 1;
            } else {
                int start = i;
                while (i < text.length() && text.charAt(i) != '.' && text.charAt(i) != '[') {
                    i++;
                }
                steps.add(text.substring(start, i));
            }
        }
        if (steps.isEmpty()) {
            throw new IllegalArgumentException("empty expression");
        }
        return new JsonPath(steps);
    }

    Object find(Object value) {
        for (Object step : steps) {
            if (value instanceof Map<?, ?> map && step instanceof String && map.containsKey(step)) {
                value = map.get(step);
            } else if (value instanceof List<?> list && step instanceof Integer index && index < list.size()) {
                value = list.get(index);
            } else {
                return MISSING;
            }
        }
        return value;
    }
}
