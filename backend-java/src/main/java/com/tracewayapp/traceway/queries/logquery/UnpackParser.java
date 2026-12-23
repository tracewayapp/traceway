package com.tracewayapp.traceway.queries.logquery;

import java.util.Map;

/** {@code | unpack}: the labels Promtail packed into a JSON line, and the line it packed them with. */
record UnpackParser() implements Stage {
    private static final String LINE = "_entry";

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
        String unpacked = line;
        for (Map.Entry<String, Object> entry : object.entrySet()) {
            if (!(entry.getValue() instanceof String value)) {
                continue;
            }
            if (entry.getKey().equals(LINE)) {
                unpacked = value;
            } else {
                labels.extract(LineLabels.escape(entry.getKey()), value);
            }
        }
        return unpacked;
    }
}
