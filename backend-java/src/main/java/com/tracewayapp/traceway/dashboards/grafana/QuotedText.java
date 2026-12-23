package com.tracewayapp.traceway.dashboards.grafana;

/** Finding string literals in PromQL, LogQL and TraceQL text. */
final class QuotedText {
    private QuotedText() {}

    static boolean opens(char c) {
        return c == '"' || c == '\'' || c == '`';
    }

    /**
     * The index just past the literal that starts at {@code start}, or the end of the text when it is not closed.
     * Backquoted strings have no escapes.
     */
    static int end(String s, int start) {
        char quote = s.charAt(start);
        for (int i = start + 1; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && quote != '`') {
                i++;
            } else if (c == quote) {
                return i + 1;
            }
        }
        return s.length();
    }
}
