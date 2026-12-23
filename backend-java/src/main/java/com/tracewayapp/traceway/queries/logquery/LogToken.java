package com.tracewayapp.traceway.queries.logquery;

import com.tracewayapp.traceway.queries.text.GoStrings;

/** @param text as written, except for a string, whose text is its value */
record LogToken(Kind kind, String text, int start, int end) {
    enum Kind {
        END, IDENTIFIER, STRING,
        /** A number, possibly with a unit (5m, 1.5s, 10KB): what the unit is depends on where it stands. */
        NUMBER,
        PUNCTUATION
    }

    boolean is(String punctuation) {
        return kind == Kind.PUNCTUATION && text.equals(punctuation);
    }

    boolean isWord(String name) {
        return kind == Kind.IDENTIFIER && text.equals(name);
    }

    @Override
    public String toString() {
        return kind == Kind.END ? "end of query" : GoStrings.quote(text);
    }
}
