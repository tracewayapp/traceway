package com.tracewayapp.traceway.queries.template;

import com.tracewayapp.traceway.queries.text.GoStrings;
import java.util.Map;

record Token(Kind kind, int position, String text, int line) {
    enum Kind {
        ERROR, BOOL, CHAR, CHAR_CONSTANT, COMPLEX, ASSIGN, DECLARE, EOF, FIELD, IDENTIFIER, LEFT_DELIMITER, LEFT_PAREN,
        NUMBER, PIPE, RAW_STRING, RIGHT_DELIMITER, RIGHT_PAREN, SPACE, STRING, TEXT, VARIABLE,
        BLOCK, BREAK, CONTINUE, DOT, DEFINE, ELSE, END, IF, NIL, RANGE, TEMPLATE, WITH;

        boolean isKeyword() {
            return compareTo(BLOCK) >= 0;
        }
    }

    static final Map<String, Kind> KEYWORDS = Map.ofEntries(Map.entry("block", Kind.BLOCK), Map.entry("break", Kind.BREAK),
        Map.entry("continue", Kind.CONTINUE), Map.entry("define", Kind.DEFINE), Map.entry("else", Kind.ELSE),
        Map.entry("end", Kind.END), Map.entry("if", Kind.IF), Map.entry("range", Kind.RANGE), Map.entry("nil", Kind.NIL),
        Map.entry("template", Kind.TEMPLATE), Map.entry("with", Kind.WITH));

    @Override
    public String toString() {
        if (kind == Kind.EOF) {
            return "EOF";
        }
        if (kind == Kind.ERROR) {
            return text;
        }
        if (kind.isKeyword()) {
            return "<" + text + ">";
        }
        if (GoStrings.utf8Length(text) > 10) {
            int end = text.offsetByCodePoints(0, Math.min(10, text.codePointCount(0, text.length())));
            return GoStrings.quote(text.substring(0, end)) + "...";
        }
        return GoStrings.quote(text);
    }
}
