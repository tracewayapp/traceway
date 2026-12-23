package com.tracewayapp.traceway.queries.tracequery;

import com.tracewayapp.traceway.queries.tracequery.FieldExpr.AttributeTest;
import com.tracewayapp.traceway.queries.tracequery.FieldExpr.Binary;
import com.tracewayapp.traceway.telemetry.store.AttributeText;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/**
 * A condition on one stored span that SQL checks. It never keeps fewer spans than the query wants; every span is checked again
 * after it is read.
 */
sealed interface SpanCondition {
    SpanCondition ANY = new Any();

    enum Field { NAME, SERVICE, STATUS, KIND, DURATION, TRACE_ID }

    record Any() implements SpanCondition {}

    /** @param value a string or a long */
    record Compare(Field field, String operator, Object value) implements SpanCondition {}

    /** An attribute of the span that is equal to a string or a long, or an array that may hold it. */
    record Holds(String key, Object value) implements SpanCondition {}

    record AllOf(List<SpanCondition> conditions) implements SpanCondition {}

    record AnyOf(List<SpanCondition> conditions) implements SpanCondition {}

    /** Attributes whose readable copy differs from the payload. */
    Set<String> REWRITTEN = Set.of(AttributeText.DEBUG_IDS, AttributeText.SESSION_ID, "exception.stacktrace", "traceway.native.span_id",
        "traceway.native.parent_span_id");
    /** Integers up to here are stored as their digits, and so are equal floats. */
    long MAX_PLAIN_INTEGER = 1_000_000_000_000_000L;

    /**
     * What every span has to meet that the query selects first. Only a trace that holds such a span can come through the
     * pipeline.
     */
    static SpanCondition of(TraceqlQuery query) {
        SpanCondition condition = of(query.pipeline());
        String service = query.tagFilters().get("server_name");
        return service == null ? condition : allOf(new Compare(Field.SERVICE, "=", service), condition);
    }

    private static SpanCondition of(Pipeline pipeline) {
        return pipeline.stages().getFirst() instanceof Pipeline.Selection(SpansetExpr expr) ? of(expr) : ANY;
    }

    private static SpanCondition of(SpansetExpr expr) {
        return switch (expr) {
            case SpansetExpr.Filter filter -> of(filter.condition());
            case SpansetExpr.Nested(Pipeline pipeline) -> of(pipeline);
            case SpansetExpr.Combined(String operator, SpansetExpr left, SpansetExpr right) -> {
                // The spans of the left side are only returned by these. For the others a partner may start outside the range.
                boolean returnsBoth = operator.equals("||") || operator.startsWith("&");
                yield returnsBoth ? anyOf(of(left), of(right)) : of(right);
            }
        };
    }

    private static SpanCondition allOf(SpanCondition... conditions) {
        List<SpanCondition> useful = Stream.of(conditions).filter(condition -> condition != ANY).toList();
        return useful.isEmpty() ? ANY : useful.size() == 1 ? useful.getFirst() : new AllOf(useful);
    }

    private static SpanCondition anyOf(SpanCondition left, SpanCondition right) {
        return left == ANY || right == ANY ? ANY : new AnyOf(List.of(left, right));
    }

    private static SpanCondition of(FieldExpr expr) {
        if (!(expr instanceof Binary binary)) {
            return ANY;
        }
        return switch (binary.operator()) {
            case "&&" -> allOf(of(binary.left()), of(binary.right()));
            case "||" -> anyOf(of(binary.left()), of(binary.right()));
            default -> {
                AttributeTest test = binary.attributeTest();
                yield test == null || !ValueMath.isComparison(test.operator()) ? ANY : of(test);
            }
        };
    }

    private static SpanCondition of(AttributeTest test) {
        String operator = test.operator();
        boolean isEquality = operator.equals("=") || operator.equals("!=");
        Attribute attribute = test.attribute();
        if (attribute.intrinsic() == null) {
            return ofAttribute(attribute, operator, test.value());
        }
        Field field = switch (attribute.intrinsic()) {
            case NAME -> Field.NAME;
            case STATUS -> Field.STATUS;
            case KIND -> Field.KIND;
            case DURATION -> Field.DURATION;
            case TRACE_ID -> Field.TRACE_ID;
            default -> null;
        };
        // A value of another type never matches the way SQL would compare it.
        return switch (test.value()) {
            case TraceValue.Text(String text) when field == Field.NAME && isEquality || field == Field.TRACE_ID && operator.equals("=") ->
                new Compare(field, operator, text);
            case TraceValue.Status(long code) when field == Field.STATUS && isEquality -> new Compare(field, operator, code);
            case TraceValue.Kind(long code) when field == Field.KIND && isEquality -> new Compare(field, operator, code);
            case TraceValue.Elapsed(long nanos) when field == Field.DURATION && !operator.endsWith("~") ->
                new Compare(field, operator, nanos);
            default -> ANY;
        };
    }

    private static SpanCondition ofAttribute(Attribute attribute, String operator, TraceValue value) {
        boolean isService = attribute.scope().equals("resource") && attribute.name().equals(TraceSpan.SERVICE_NAME);
        if (isService && (operator.equals("=") || operator.equals("!=")) && value instanceof TraceValue.Text(String name)) {
            return new Compare(Field.SERVICE, operator, name);
        }
        boolean isReadable = attribute.scope().equals("span") && !REWRITTEN.contains(attribute.name())
            && attribute.name().chars().noneMatch(c -> "\0\"\\".indexOf(c) >= 0);
        if (!isReadable || !operator.equals("=")) {
            return ANY;
        }
        return switch (value) {
            case TraceValue.Text(String text) -> new Holds(attribute.name(), text);
            case TraceValue.Int(long number) when Math.abs(number) < MAX_PLAIN_INTEGER && number != Long.MIN_VALUE ->
                new Holds(attribute.name(), number);
            default -> ANY;
        };
    }
}
