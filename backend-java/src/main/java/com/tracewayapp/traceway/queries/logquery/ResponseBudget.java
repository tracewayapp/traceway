package com.tracewayapp.traceway.queries.logquery;

import com.tracewayapp.traceway.queries.QueryError;
import com.tracewayapp.traceway.queries.text.GoStrings;

/** Bounds the memory of a result by its size as JSON, as a limit on lines alone does not. */
final class ResponseBudget {
    private final int limit;
    private long left;

    ResponseBudget(int limit) {
        this.limit = limit;
        this.left = limit;
    }

    /** Repeated stream labels count each time, with room for the timestamp and what wraps them. */
    void charge(String line, LineLabels labels) {
        left -= 256 + cost(line);
        labels.entries().forEach((name, entry) -> left -= 64 + cost(name) + cost(entry.value()));
        if (left < 0) {
            throw QueryError.execution("the log result exceeds the " + (limit >> 20)
                + " MiB response budget; reduce the limit, shorten the range or return fewer labels");
        }
    }

    private static long cost(String s) {
        long bytes = GoStrings.utf8Length(s);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') {
                bytes++;
            } else if (c < ' ' || c == '<' || c == '>' || c == '&' || c == '\u2028' || c == '\u2029' || c == '\ufffd') {
                bytes += 5;
            }
        }
        return bytes;
    }
}
