package com.tracewayapp.traceway.symbolicator.sourcemap.js;

/**
 * What the scan has to know of the token it just read to tell what the next one means.
 *
 * @param scope     the function whose parameters end here, {@link FunctionRanges#NONE} for any other token
 * @param statement whether a statement ends with this {@code }}, or with the body that follows these parameters
 */
record Token(Kind kind, int scope, boolean statement) {
    enum Kind {
        START,
        WORD,
        /** A word that wants an expression after it: {@code return}, {@code typeof}, {@code case}. */
        OPERATOR,
        /** {@code else}, {@code do}, {@code try}, {@code finally}, {@code export}: a statement follows. */
        CLAUSE,
        DEFAULT,
        /** {@code if}, {@code for}, {@code while}, {@code with}, {@code switch}, {@code catch}: a parenthesis follows. */
        CONTROL,
        VALUE,
        ARROW,
        DOT,
        /** The {@code :} of a label or a {@code case}. */
        LABEL,
        /** The <code>{</code> of statements, or {@code ;}. */
        BREAK,
        /** {@code ]}, or a {@code ++} or {@code --} behind its operand. */
        SUFFIX,
        PUNCTUATION,
        CLOSE,
        /** The {@code )} after the head of an {@code if} or a loop. */
        CLOSE_CONTROL,
        CLOSE_PARAMETERS,
        CLOSE_BRACE
    }

    static final Token START = of(Kind.START);
    static final Token WORD = of(Kind.WORD);
    static final Token OPERATOR = of(Kind.OPERATOR);
    static final Token CLAUSE = of(Kind.CLAUSE);
    static final Token DEFAULT = of(Kind.DEFAULT);
    static final Token CONTROL = of(Kind.CONTROL);
    static final Token VALUE = of(Kind.VALUE);
    static final Token ARROW = of(Kind.ARROW);
    static final Token DOT = of(Kind.DOT);
    static final Token LABEL = of(Kind.LABEL);
    static final Token BREAK = of(Kind.BREAK);
    static final Token SUFFIX = of(Kind.SUFFIX);
    static final Token PUNCTUATION = of(Kind.PUNCTUATION);
    static final Token CLOSE = of(Kind.CLOSE);
    static final Token CLOSE_CONTROL = of(Kind.CLOSE_CONTROL);
    private static final Token END_OF_STATEMENT = new Token(Kind.CLOSE_BRACE, FunctionRanges.NONE, true);
    private static final Token END_OF_EXPRESSION = new Token(Kind.CLOSE_BRACE, FunctionRanges.NONE, false);

    private static Token of(Kind kind) {
        return new Token(kind, FunctionRanges.NONE, false);
    }

    static Token closeParameters(int scope, boolean statement) {
        return new Token(Kind.CLOSE_PARAMETERS, scope, statement);
    }

    static Token closeBrace(boolean statement) {
        return statement ? END_OF_STATEMENT : END_OF_EXPRESSION;
    }

    /** Whether an expression can end here, so that a new line may end the statement. */
    boolean endsExpression() {
        return switch (kind) {
            case WORD, VALUE, SUFFIX, CLOSE, CLOSE_CONTROL, CLOSE_PARAMETERS, CLOSE_BRACE -> true;
            default -> false;
        };
    }

    /** Whether a statement begins with whatever follows, given that statements stand here. */
    boolean statementFollows() {
        return switch (kind) {
            case START, CLAUSE, DEFAULT, LABEL, BREAK, CLOSE_CONTROL, CLOSE_BRACE -> true;
            default -> false;
        };
    }

    /** Whether a {@code /} begins a regular expression; otherwise it divides. */
    boolean regexFollows() {
        return switch (kind) {
            case WORD, VALUE, DOT, SUFFIX, CLOSE, CLOSE_PARAMETERS -> false;
            case CLOSE_BRACE -> statement;
            default -> true;
        };
    }

    /** Whether a <code>{</code> that belongs to no function or class opens statements; otherwise it opens an object. */
    boolean blockFollows(boolean newline) {
        return switch (kind) {
            case START, CLAUSE, CONTROL, LABEL, BREAK, CLOSE, CLOSE_CONTROL, CLOSE_PARAMETERS, CLOSE_BRACE -> true;
            case WORD, VALUE -> newline;
            default -> false;
        };
    }
}
