package com.tracewayapp.traceway.symbolicator.sourcemap.js;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * JavaScript tokens in the order goja declares them: everything from {@link #IDENTIFIER} on may follow a dot, and
 * everything after {@link #ESCAPED_RESERVED_WORD} may also name a binding.
 */
enum Token {
    ILLEGAL, EOF, STRING, NUMBER,

    PLUS, MINUS, MULTIPLY, EXPONENT, SLASH, REMAINDER,
    AND, OR, EXCLUSIVE_OR, SHIFT_LEFT, SHIFT_RIGHT, UNSIGNED_SHIFT_RIGHT,

    /** Every compound assignment but {@code /=}, which can also open a regular expression. */
    COMPOUND_ASSIGN, QUOTIENT_ASSIGN,

    LOGICAL_AND, LOGICAL_OR, COALESCE, INCREMENT, DECREMENT,
    EQUAL, STRICT_EQUAL, LESS, GREATER, ASSIGN, NOT, BITWISE_NOT,
    NOT_EQUAL, STRICT_NOT_EQUAL, LESS_OR_EQUAL, GREATER_OR_EQUAL,

    LEFT_PARENTHESIS, LEFT_BRACKET, LEFT_BRACE, COMMA, PERIOD,
    RIGHT_PARENTHESIS, RIGHT_BRACKET, RIGHT_BRACE, SEMICOLON, COLON,
    QUESTION_MARK, QUESTION_DOT, ARROW, ELLIPSIS, BACKTICK,

    PRIVATE_IDENTIFIER,

    IDENTIFIER,
    /** {@code enum}, {@code export} and {@code import}. */
    KEYWORD,
    BOOLEAN, NULL,
    IF, IN, DO, VAR, FOR, NEW, TRY, THIS, ELSE, CASE, VOID, WITH,
    CONST, WHILE, BREAK, CATCH, THROW, CLASS, SUPER,
    RETURN, TYPEOF, DELETE, SWITCH, DEFAULT, FINALLY, EXTENDS,
    FUNCTION, CONTINUE, DEBUGGER, INSTANCEOF,

    ESCAPED_RESERVED_WORD,

    LET, STATIC, ASYNC, AWAIT, YIELD;

    private static final int LONGEST_KEYWORD = "instanceof".length();
    private static final Map<String, Token> KEYWORDS = keywords();

    private static Map<String, Token> keywords() {
        Map<String, Token> words = new HashMap<>();
        for (Token token : values()) {
            if (token.ordinal() >= IF.ordinal() && token != ESCAPED_RESERVED_WORD) {
                words.put(token.name().toLowerCase(Locale.ROOT), token);
            }
        }
        words.put("true", BOOLEAN);
        words.put("false", BOOLEAN);
        words.put("null", NULL);
        words.put("enum", KEYWORD);
        words.put("export", KEYWORD);
        words.put("import", KEYWORD);
        return Map.copyOf(words);
    }

    static boolean mayBeKeyword(int length) {
        return length > 1 && length <= LONGEST_KEYWORD;
    }

    /** The keyword's token, or null. */
    static Token keyword(String word) {
        return KEYWORDS.get(word);
    }

    /** Whether it is a valid property name after a dot. */
    boolean isName() {
        return ordinal() >= IDENTIFIER.ordinal();
    }

    boolean isUnreserved() {
        return ordinal() > ESCAPED_RESERVED_WORD.ordinal();
    }
}
