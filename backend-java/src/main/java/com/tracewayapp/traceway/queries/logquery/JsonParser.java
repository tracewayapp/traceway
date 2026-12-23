package com.tracewayapp.traceway.queries.logquery;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** {@code | json}: every scalar of the line's object, or the fields asked for. */
record JsonParser(List<Extraction> fields, List<JsonPath> paths) implements Stage {
    static JsonParser of(List<Extraction> fields) {
        List<JsonPath> paths = new ArrayList<>();
        for (Extraction field : fields) {
            paths.add(JsonPath.parse(field.expression()));
        }
        return new JsonParser(fields, paths);
    }

    @Override
    public boolean exposesLine() {
        return true;
    }

    @Override
    public String apply(String line, long nanos, LineLabels labels) {
        Map<String, Object> object;
        try {
            object = JsonText.object(line);
        } catch (JsonText.SyntaxException e) {
            labels.fail(LineError.JSON, e.getMessage());
            return line;
        }
        if (fields.isEmpty()) {
            flatten("", object, labels);
        }
        for (int i = 0; i < fields.size(); i++) {
            Object value = paths.get(i).find(object);
            if (value != JsonPath.MISSING) {
                labels.extract(fields.get(i).name(), JsonText.show(value));
            }
        }
        return line;
    }

    /** Nested keys are joined with underscores and arrays are skipped, as Loki does. */
    private static void flatten(String prefix, Map<?, ?> object, LineLabels labels) {
        object.forEach((key, value) -> {
            String name = prefix + LineLabels.escape((String) key);
            if (value instanceof Map<?, ?> nested) {
                flatten(name + "_", nested, labels);
            } else if (value != null && !(value instanceof List)) {
                labels.extract(name, JsonText.show(value));
            }
        });
    }
}
