package com.tracewayapp.traceway.queries.tracequery;

import com.tracewayapp.traceway.queries.text.GoRegex;
import java.util.function.Consumer;

/** An expression over the values of one span, or of a spanset once it is reduced by an aggregate. */
sealed interface FieldExpr {
    record Literal(TraceValue value) implements FieldExpr {}

    record Reference(Attribute attribute) implements FieldExpr {}

    record Unary(String operator, FieldExpr operand) implements FieldExpr {}

    /** @param regex of =~ and !~, else null */
    record Binary(String operator, FieldExpr left, FieldExpr right, GoRegex regex) implements FieldExpr {
        Binary(String operator, FieldExpr left, FieldExpr right) {
            this(operator, left, right, null);
        }

        /** The comparison as one of an attribute with a literal, whichever side they are on; null when it is another. */
        AttributeTest attributeTest() {
            if (left instanceof Reference(Attribute attribute) && right instanceof Literal(TraceValue value)) {
                return new AttributeTest(attribute, operator, value);
            }
            if (left instanceof Literal(TraceValue value) && right instanceof Reference(Attribute attribute)) {
                return new AttributeTest(attribute, ValueMath.mirror(operator), value);
            }
            return null;
        }
    }

    record AttributeTest(Attribute attribute, String operator, TraceValue value) {}

    /** count, avg, min, max or sum over the spans of a spanset. The operand of count is null. */
    record Aggregate(String function, FieldExpr operand) implements FieldExpr {}

    /** Hands over every attribute an expression reads. */
    static void forEachAttribute(FieldExpr expr, Consumer<Attribute> consumer) {
        switch (expr) {
            case null -> { }
            case Literal _ -> { }
            case Reference(Attribute attribute) -> consumer.accept(attribute);
            case Unary(_, FieldExpr operand) -> forEachAttribute(operand, consumer);
            case Aggregate(_, FieldExpr operand) -> forEachAttribute(operand, consumer);
            case Binary binary -> {
                forEachAttribute(binary.left, consumer);
                forEachAttribute(binary.right, consumer);
            }
        }
    }
}
