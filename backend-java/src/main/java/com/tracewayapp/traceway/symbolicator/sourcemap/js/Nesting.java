package com.tracewayapp.traceway.symbolicator.sourcemap.js;

import java.util.ArrayList;
import java.util.List;

/** An open bracket, brace or template, or the script as a whole, and what the scan keeps for it until it closes. */
final class Nesting {
    enum Kind {
        PARENTHESIS(')'),
        /** The head of an {@code if} or a loop. */
        CONTROL(')'),
        PARAMETERS(')'),
        BRACKET(']'),
        /** Statements. */
        BLOCK('}'),
        OBJECT('}'),
        CLASS('}'),
        TEMPLATE('}');

        final char closer;

        Kind(char closer) {
            this.closer = closer;
        }
    }

    /** @param ternaries how many conditional expressions were open where this arrow function began */
    record Arrow(int scope, int ternaries) {}

    /** A function or class whose body has not begun. */
    record Pending(int scope, boolean statement) {}

    final Kind kind;
    /** Where an arrow function begins whose parameters these are. */
    final int start;
    /** The function or class that this is the body of, or whose parameters it holds. */
    final int scope;
    /** Whether a statement ends where this ends, or where the body after these parameters does. */
    final boolean statement;
    int ternaries;
    /** In an object or a class: whether the name of a member is still being read. */
    boolean inKey;
    /** The arrow functions with an expression for a body. */
    final List<Arrow> arrows = new ArrayList<>();
    final List<Pending> classes = new ArrayList<>();

    private Nesting(Kind kind, int start, int scope, boolean statement) {
        this.kind = kind;
        this.start = start;
        this.scope = scope;
        this.statement = statement;
        inKey = kind == Kind.OBJECT || kind == Kind.CLASS;
    }

    static Nesting of(Kind kind) {
        return new Nesting(kind, 0, FunctionRanges.NONE, false);
    }

    static Nesting statements() {
        return new Nesting(Kind.BLOCK, 0, FunctionRanges.NONE, true);
    }

    static Nesting body(Kind kind, int scope, boolean statement) {
        return new Nesting(kind, 0, scope, statement);
    }

    static Nesting parentheses(Kind kind, int start) {
        return new Nesting(kind, start, FunctionRanges.NONE, false);
    }

    static Nesting parameters(int start, int scope, boolean statement) {
        return new Nesting(Kind.PARAMETERS, start, scope, statement);
    }
}
