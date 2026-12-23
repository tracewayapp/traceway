package com.tracewayapp.traceway.queries.promql.parser;

import java.nio.charset.StandardCharsets;

/** Where something stands in a query, in bytes of its UTF-8 form. */
public record PositionRange(int start, int end) {
    public static final PositionRange NONE = new PositionRange(-1, -1);
    public static final PositionRange ZERO = new PositionRange(0, 0);

    static PositionRange of(PositionRange first, PositionRange last) {
        return new PositionRange(first.start, last.end);
    }

    /** {@code line:column} of the start, both counted from one. */
    public String startIn(String query) {
        if (query.isEmpty()) {
            return "unknown position";
        }
        byte[] bytes = query.getBytes(StandardCharsets.UTF_8);
        if (start < 0 || start > bytes.length) {
            return "invalid position";
        }
        int lastBreak = -1;
        int line = 1;
        for (int i = 0; i < start; i++) {
            if (bytes[i] == '\n') {
                lastBreak = i;
                line++;
            }
        }
        return line + ":" + (start - lastBreak);
    }
}
