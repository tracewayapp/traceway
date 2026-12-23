package com.tracewayapp.traceway.queries.template;

import com.tracewayapp.traceway.queries.template.Token.Kind;
import com.tracewayapp.traceway.queries.text.GoStrings;
import java.util.ArrayList;
import java.util.List;

/** Splits a template into tokens, by the rules of {@code text/template/parse}. The last token is an error or EOF. */
final class TemplateLexer {
    private static final int EOF = -1;
    private static final String LEFT = "{{";
    private static final String RIGHT = "}}";

    private final String input;
    private final List<Token> tokens = new ArrayList<>();
    private int position;
    private int start;
    private int line = 1;
    private int startLine = 1;
    private int parenDepth;
    private boolean inAction;

    private TemplateLexer(String input) {
        this.input = input;
    }

    static List<Token> lex(String input) {
        TemplateLexer lexer = new TemplateLexer(input);
        while (lexer.tokens.isEmpty() || !lexer.isDone()) {
            if (lexer.inAction) {
                lexer.action();
            } else {
                lexer.text();
            }
        }
        return lexer.tokens;
    }

    private boolean isDone() {
        Kind last = tokens.getLast().kind();
        return last == Kind.EOF || last == Kind.ERROR;
    }

    private int next() {
        if (position >= input.length()) {
            return EOF;
        }
        int c = input.codePointAt(position);
        position += Character.charCount(c);
        return c;
    }

    private int peek() {
        return position >= input.length() ? EOF : input.codePointAt(position);
    }

    private boolean at(String text) {
        return input.startsWith(text, position);
    }

    private String pending() {
        return input.substring(start, position);
    }

    private void emit(Kind kind) {
        tokens.add(new Token(kind, start, pending(), startLine));
        ignore();
    }

    /** Skips the text of the current token. */
    private void ignore() {
        for (int i = start; i < position; i++) {
            if (input.charAt(i) == '\n') {
                line++;
            }
        }
        start = position;
        startLine = line;
    }

    private void fail(String message) {
        tokens.add(new Token(Kind.ERROR, start, message, startLine));
    }

    private void text() {
        int action = input.indexOf(LEFT, position);
        if (action < 0) {
            position = input.length();
            if (position > start) {
                emit(Kind.TEXT);
            } else {
                emit(Kind.EOF);
            }
            return;
        }
        int end = action;
        if (trimsLeft(action + 2)) {
            while (end > start && isSpace(input.charAt(end - 1))) {
                end--;
            }
        }
        position = end;
        if (end > start) {
            emit(Kind.TEXT);
        }
        position = action;
        ignore();
        leftDelimiter();
    }

    private boolean trimsLeft(int at) {
        return at + 1 < input.length() && input.charAt(at) == '-' && isSpace(input.charAt(at + 1));
    }

    private boolean trimsRight(int at) {
        return at + 1 < input.length() && isSpace(input.charAt(at)) && input.charAt(at + 1) == '-';
    }

    private void leftDelimiter() {
        int marker = trimsLeft(position + 2) ? 2 : 0;
        position += 2;
        if (input.startsWith("/*", position + marker)) {
            position += marker;
            ignore();
            comment();
            return;
        }
        emit(Kind.LEFT_DELIMITER);
        inAction = true;
        position += marker;
        ignore();
        parenDepth = 0;
    }

    private void comment() {
        int end = input.indexOf("*/", position + 2);
        if (end < 0) {
            fail("unclosed comment");
            return;
        }
        position = end + 2;
        boolean trims = trimsRight(position) && input.startsWith(RIGHT, position + 2);
        if (!trims && !at(RIGHT)) {
            fail("comment ends before closing delimiter");
            return;
        }
        position += trims ? 4 : 2;
        if (trims) {
            skipSpace();
        }
        ignore();
    }

    private void skipSpace() {
        while (position < input.length() && isSpace(input.charAt(position))) {
            position++;
        }
    }

    private void rightDelimiter(boolean trims) {
        if (trims) {
            position += 2;
            ignore();
        }
        position += 2;
        emit(Kind.RIGHT_DELIMITER);
        if (trims) {
            skipSpace();
            ignore();
        }
        inAction = false;
    }

    private void action() {
        boolean trims = trimsRight(position) && input.startsWith(RIGHT, position + 2);
        if (trims || at(RIGHT)) {
            if (parenDepth == 0) {
                rightDelimiter(trims);
            } else {
                fail("unclosed left paren");
            }
            return;
        }
        int c = next();
        switch (c) {
            case EOF -> fail("unclosed action");
            case ' ', '\t', '\r', '\n' -> space();
            case '=' -> emit(Kind.ASSIGN);
            case ':' -> {
                if (next() == '=') {
                    emit(Kind.DECLARE);
                } else {
                    fail("expected :=");
                }
            }
            case '|' -> emit(Kind.PIPE);
            case '"' -> quoted('"', Kind.STRING, "unterminated quoted string");
            case '\'' -> quoted('\'', Kind.CHAR_CONSTANT, "unterminated character constant");
            case '`' -> rawString();
            case '$' -> path(Kind.VARIABLE);
            case '(' -> {
                parenDepth++;
                emit(Kind.LEFT_PAREN);
            }
            case ')' -> {
                if (--parenDepth < 0) {
                    fail("unexpected right paren");
                } else {
                    emit(Kind.RIGHT_PAREN);
                }
            }
            default -> word(c);
        }
    }

    private void word(int c) {
        if (c == '.' && position < input.length() && !isDigit(input.charAt(position))) {
            path(Kind.FIELD);
        } else if (c == '.' || c == '+' || c == '-' || isDigit(c)) {
            position = start;
            number();
        } else if (isAlphaNumeric(c)) {
            identifier();
        } else if (c < 0x80 && GoStrings.isPrint(c)) {
            emit(Kind.CHAR);
        } else {
            fail("unrecognized character in action: " + describe(c));
        }
    }

    private void space() {
        while (isSpace(peek())) {
            position++;
        }
        if (trimsRight(position - 1) && input.startsWith(RIGHT, position + 1)) {
            position--;
            if (position == start) {
                rightDelimiter(true);
                return;
            }
        }
        emit(Kind.SPACE);
    }

    private void identifier() {
        skipAlphaNumeric();
        if (!atTerminator()) {
            fail("bad character " + describe(peek()));
            return;
        }
        String word = pending();
        Kind keyword = Token.KEYWORDS.get(word);
        if (keyword != null) {
            emit(keyword);
        } else {
            emit(word.equals("true") || word.equals("false") ? Kind.BOOL : Kind.IDENTIFIER);
        }
    }

    private void skipAlphaNumeric() {
        while (isAlphaNumeric(peek())) {
            next();
        }
    }

    /** What follows a dot or a dollar sign. */
    private void path(Kind kind) {
        if (atTerminator()) {
            emit(kind == Kind.VARIABLE ? kind : Kind.DOT);
            return;
        }
        skipAlphaNumeric();
        if (atTerminator()) {
            emit(kind);
        } else {
            fail("bad character " + describe(peek()));
        }
    }

    private boolean atTerminator() {
        int c = peek();
        return isSpace(c) || c == EOF || ".,|:)(".indexOf(c) >= 0 || at(RIGHT);
    }

    private void quoted(char quote, Kind kind, String unterminated) {
        while (true) {
            int c = next();
            if (c == '\\') {
                c = next();
                if (c != EOF && c != '\n') {
                    continue;
                }
            }
            if (c == EOF || c == '\n') {
                fail(unterminated);
                return;
            }
            if (c == quote) {
                emit(kind);
                return;
            }
        }
    }

    private void rawString() {
        int end = input.indexOf('`', position);
        if (end < 0) {
            fail("unterminated raw quoted string");
            return;
        }
        position = end + 1;
        emit(Kind.RAW_STRING);
    }

    private void number() {
        if (!scanNumber()) {
            fail("bad number syntax: " + GoStrings.quote(pending()));
            return;
        }
        if (peek() == '+' || peek() == '-') {
            if (!scanNumber() || input.charAt(position - 1) != 'i') {
                fail("bad number syntax: " + GoStrings.quote(pending()));
                return;
            }
            emit(Kind.COMPLEX);
            return;
        }
        emit(Kind.NUMBER);
    }

    private boolean accept(String valid) {
        int c = peek();
        if (c != EOF && valid.indexOf(c) >= 0) {
            next();
            return true;
        }
        return false;
    }

    private void acceptRun(String valid) {
        while (accept(valid)) {
            // accept advances.
        }
    }

    private boolean scanNumber() {
        String decimal = "0123456789_";
        String digits = decimal;
        String exponent = "eE";
        accept("+-");
        if (accept("0")) {
            if (accept("xX")) {
                digits = "0123456789abcdefABCDEF_";
                exponent = "pP";
            } else if (accept("oO")) {
                digits = "01234567_";
                exponent = "";
            } else if (accept("bB")) {
                digits = "01_";
                exponent = "";
            }
        }
        acceptRun(digits);
        if (accept(".")) {
            acceptRun(digits);
        }
        if (accept(exponent)) {
            accept("+-");
            acceptRun(decimal);
        }
        accept("i");
        if (isAlphaNumeric(peek())) {
            next();
            return false;
        }
        return true;
    }

    /** fmt's {@code %#U}. */
    private static String describe(int c) {
        return String.format("U+%04X", c) + (GoStrings.isPrint(c) ? " '" + Character.toString(c) + "'" : "");
    }

    private static boolean isSpace(int c) {
        return c == ' ' || c == '\t' || c == '\r' || c == '\n';
    }

    private static boolean isDigit(int c) {
        return c >= '0' && c <= '9';
    }

    private static boolean isAlphaNumeric(int c) {
        return c != EOF && (c == '_' || Character.isLetter(c) || Character.getType(c) == Character.DECIMAL_DIGIT_NUMBER);
    }
}
