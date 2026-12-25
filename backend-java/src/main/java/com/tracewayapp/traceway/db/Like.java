package com.tracewayapp.traceway.db;

import java.util.Locale;

/**
 * Patterns that search for a text as it is written: {@code "name LIKE :search" + Like.ESCAPE}. The escape character is
 * not the usual backslash, which parsers of named parameters may take for the escape of the quote after it.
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
