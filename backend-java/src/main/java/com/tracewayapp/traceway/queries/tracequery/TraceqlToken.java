package com.tracewayapp.traceway.queries.tracequery;

/** @param position in bytes from the start of the query */
record TraceqlToken(Kind kind, String text, int position, Object content) {
    enum Kind { END, WORD, ATTRIBUTE, LITERAL, MIN_INTEGER, OPERATOR }

    /** The content of an attribute: the scope written before it, and whether a colon made it an intrinsic. */
    record Name(String scope, String name, boolean isIntrinsic) {}

    boolean is(String operator) {
        return kind == Kind.OPERATOR && text.equals(operator);
    }

    boolean isWord(String word) {
        return kind == Kind.WORD && text.equals(word);
    }

    /** The value of a literal, null for any other token. */
    TraceValue literal() {
        return content instanceof TraceValue value ? value : null;
    }
}
