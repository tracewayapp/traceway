package com.tracewayapp.traceway.queries.logquery;

import com.tracewayapp.traceway.queries.text.GoStrings;
import java.util.ArrayList;
import java.util.List;

final class LogLexer {
    /** Longest first, so that |= wins over |. Only PromQL around range aggregations uses the last two; its parser judges them. */
    private static final String[] PUNCTUATION = {
        "|=", "|~", "|>", "!=", "!~", "!>", "=~", "==", ">=", "<=",
        "{", "}", "(", ")", "[", "]", ",", "=", "|", ">", "<", "+", "-", "*", "/", "%", "^", ":", "@"
    };

    private final String query;
    private final List<LogToken> tokens = new ArrayList<>();
    private int at;

    private LogLexer(String query) {
        this.query = query;
    }

    /** Throws {@link LogParseException}. The last token is always the end of the query. */
    static List<LogToken> lex(String query) {
        LogLexer lexer = new LogLexer(query);
        while (lexer.at < query.length()) {
            lexer.next();
        }
        lexer.tokens.add(new LogToken(LogToken.Kind.END, "", query.length(), query.length()));
        return lexer.tokens;
    }

    static boolean isAlphanumeric(char c) {
        return c >= '0' && c <= '9' || c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z';
    }

    private static boolean isDigit(char c) {
        return c >= '0' && c <= '9';
    }

    private char peek(int offset) {
        return at + offset < query.length() ? query.charAt(at + offset) : 0;
    }

    private LogParseException error(String message) {
        return new LogParseException(query, at, message);
    }

    private void add(LogToken.Kind kind, String text, int end) {
        tokens.add(new LogToken(kind, text, at, end));
        at = end;
    }

    private void next() {
        char c = query.charAt(at);
        if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
            at++;
        } else if (c == '#') {
            int end = query.indexOf('\n', at);
            at = end < 0 ? query.length() : end;
        } else if (c == '"') {
            int end = endOfQuoted(query, at);
            if (end < 0) {
                throw error("unterminated string");
            }
            String written = query.substring(at, end);
            String value = GoStrings.unquote(written);
            if (value == null) {
                throw error("invalid string " + written + ": invalid syntax");
            }
            add(LogToken.Kind.STRING, value, end);
        } else if (c == '`') {
            int end = query.indexOf('`', at + 1);
            if (end < 0) {
                throw error("unterminated raw string");
            }
            add(LogToken.Kind.STRING, query.substring(at + 1, end), end + 1);
        } else if (isDigit(c) || c == '.' && isDigit(peek(1))) {
            number();
        } else if (c == '_' || isAlphanumeric(c)) {
            int end = at;
            while (end < query.length() && (isAlphanumeric(query.charAt(end)) || "_:".indexOf(query.charAt(end)) >= 0)) {
                end++;
            }
            add(LogToken.Kind.IDENTIFIER, query.substring(at, end), end);
        } else if (c == '$') {
            int end = at + 1;
            while (end < query.length() && (isAlphanumeric(query.charAt(end)) || query.charAt(end) == '_')) {
                end++;
            }
            throw error(query.substring(at, end) + " is a variable the client should have replaced");
        } else {
            punctuation();
        }
    }

    /** The index after the closing quote, -1 when the string does not end on its line. */
    static int endOfQuoted(String text, int start) {
        for (int i = start + 1; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\\') {
                i++;
            } else if (c == '"') {
                return i + 1;
            } else if (c == '\n') {
                return -1;
            }
        }
        return -1;
    }

    private void number() {
        int end = at;
        while (end < query.length() && (isAlphanumeric(query.charAt(end)) || query.charAt(end) == '.')) {
            char c = query.charAt(end);
            // The sign of an exponent belongs to the number: 1e-3.
            boolean isSigned = (c == 'e' || c == 'E') && end + 1 < query.length() && "+-".indexOf(query.charAt(end + 1)) >= 0
                && query.substring(at, end).chars().allMatch(d -> d == '.' || isDigit((char) d));
            end += isSigned ? 2 : 1;
        }
        if (query.startsWith("\u00b5s", end) || query.startsWith("\u03bcs", end)) {
            end += 2;
        }
        add(LogToken.Kind.NUMBER, query.substring(at, end), end);
    }

    private void punctuation() {
        for (String text : PUNCTUATION) {
            if (query.startsWith(text, at)) {
                add(LogToken.Kind.PUNCTUATION, text, at + text.length());
                return;
            }
        }
        throw error("unexpected character " + GoStrings.quoteRune(query.codePointAt(at)));
    }
}
