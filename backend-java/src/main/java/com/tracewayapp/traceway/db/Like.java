package com.tracewayapp.traceway.db;

import java.util.Locale;

/**
 * Patterns that search for a text as it is written: {@code "name LIKE :search" + Like.ESCAPE}. The escape character is
 * not the usual backslash, because JDBI's SQL parser takes {@code '\'} for the start of a longer string.
 */
public final class Like {
    private Like() {}

    public static final String ESCAPE = " ESCAPE '!'";

    public static String escape(String s) {
        return s.replace("!", "!!").replace("%", "!%").replace("_", "!_");
    }

    /** Matches a lower-cased column that contains the text. */
    public static String contains(String search) {
        return "%" + escape(search.toLowerCase(Locale.ROOT)) + "%";
    }
}
