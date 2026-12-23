package com.tracewayapp.traceway.symbolication.sourcemap.js;

import java.util.List;

/**
 * As much of a parsed expression as later decisions need: where it ends, whether it can be assigned to, and what is
 * inside a literal that may turn out to be a destructuring pattern.
 *
 * @param end where goja's AST says the expression ends, which is not always where its text ends
 * @param left the target of an assignment, the value of a spread or a property
 * @param items the elements of a sequence, array or object; null for an array hole
 */
record Node(Kind kind, int end, Node left, List<Node> items, String name) {
    enum Kind {
        IDENTIFIER, MEMBER, CALL, INCREMENT, UNARY, LOGICAL_AND,
        ASSIGN, COMPOUND_ASSIGN, SEQUENCE, SPREAD,
        ARRAY, OBJECT, ARRAY_PATTERN, OBJECT_PATTERN,
        PROPERTY, METHOD, SHORTHAND,
        BAD, OTHER
    }

    static Node of(Kind kind, int end) {
        return new Node(kind, end, null, null, null);
    }

    static Node identifier(int end, String name) {
        return new Node(Kind.IDENTIFIER, end, null, null, name);
    }

    static Node with(Kind kind, int end, Node left) {
        return new Node(kind, end, left, null, null);
    }

    static Node list(Kind kind, int end, List<Node> items) {
        return new Node(kind, end, null, items, null);
    }

    boolean is(Kind other) {
        return kind == other;
    }

    boolean isSimpleTarget() {
        return kind == Kind.IDENTIFIER || kind == Kind.MEMBER;
    }

    boolean isPattern() {
        return kind == Kind.ARRAY_PATTERN || kind == Kind.OBJECT_PATTERN;
    }
}
