package com.tracewayapp.traceway.monitors.store;

import java.util.Locale;

/** Patterns for {@code LIKE ... ESCAPE '\'}. */
final class Like {
    private Like() {}

    static String escape(String s) {
        return s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    /** Matches a lower-cased column that contains the text. */
    static String contains(String search) {
        return "%" + escape(search.toLowerCase(Locale.ROOT)) + "%";
    }
}
