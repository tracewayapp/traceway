package com.tracewayapp.traceway.queries.tracequery;

import com.google.protobuf.ByteString;
import com.tracewayapp.traceway.queries.tracequery.FieldExpr.Aggregate;
import com.tracewayapp.traceway.queries.tracequery.FieldExpr.Binary;
import com.tracewayapp.traceway.queries.tracequery.FieldExpr.Literal;
import com.tracewayapp.traceway.queries.tracequery.FieldExpr.Reference;
import com.tracewayapp.traceway.queries.tracequery.FieldExpr.Unary;
import com.tracewayapp.traceway.queries.tracequery.TraceValue.Elapsed;
import com.tracewayapp.traceway.queries.tracequery.TraceValue.Flag;
import com.tracewayapp.traceway.queries.tracequery.TraceValue.Int;
import com.tracewayapp.traceway.queries.tracequery.TraceValue.Many;
import com.tracewayapp.traceway.queries.tracequery.TraceValue.Text;
import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.proto.trace.v1.Span;
import java.util.HexFormat;
import java.util.List;
import java.util.function.Function;

/**
 * A span with the event and the link that a filter matched, which later stages read event and link values from.
 *
 * @param event null before a filter matched one, as is {@code link}
 */
record SelectedSpan(TraceSpan span, Span.Event event, Span.Link link) {
    private static final TraceValue MINUS_ONE = new Int(-1);

    static SelectedSpan of(TraceSpan span) {
        return new SelectedSpan(span, null, null);
    }

    int order() {
        return span.order;
    }

    /** Adds the event and the link another selection of the same span matched, where this one has none. */
    SelectedSpan mergedWith(SelectedSpan other) {
        return new SelectedSpan(span, event == null ? other.event : event, link == null ? other.link : link);
    }

    /** The selection when the filter matches the span, for one that reads them on any of its events or links; else null. */
    SelectedSpan matching(SpansetExpr.Filter filter) {
        if (filter.condition() == null) {
            return this;
        }
        if (!filter.ofEvents() || span.otlp().getEventsCount() == 0) {
            return matchingLink(filter);
        }
        for (Span.Event candidate : span.otlp().getEventsList()) {
            SelectedSpan match = new SelectedSpan(span, candidate, link).matchingLink(filter);
            if (match != null) {
                return match;
            }
        }
        return null;
    }

    private SelectedSpan matchingLink(SpansetExpr.Filter filter) {
        if (!filter.ofLinks() || span.otlp().getLinksCount() == 0) {
            return evaluate(filter.condition()).isTrue() ? this : null;
        }
        for (Span.Link candidate : span.otlp().getLinksList()) {
            SelectedSpan match = new SelectedSpan(span, event, candidate);
            if (match.evaluate(filter.condition()).isTrue()) {
                return match;
            }
        }
        return null;
    }

    TraceValue evaluate(FieldExpr expr) {
        return switch (expr) {
            case Literal(TraceValue value) -> value;
            case Reference(Attribute attribute) -> value(attribute);
            case Unary(String operator, FieldExpr operand) -> {
                TraceValue value = evaluate(operand);
                if (operator.equals("!")) {
                    yield value instanceof Flag(boolean flag) ? new Flag(!flag) : TraceValue.MISSING;
                }
                yield ValueMath.compute("*", value, MINUS_ONE);
            }
            case Binary binary -> evaluate(binary);
            case Aggregate _ -> TraceValue.MISSING;
        };
    }

    private TraceValue evaluate(Binary binary) {
        String operator = binary.operator();
        if (operator.equals("&&")) {
            return new Flag(evaluate(binary.left()).isTrue() && evaluate(binary.right()).isTrue());
        }
        if (operator.equals("||")) {
            return new Flag(evaluate(binary.left()).isTrue() || evaluate(binary.right()).isTrue());
        }
        TraceValue left = evaluate(binary.left());
        TraceValue right = evaluate(binary.right());
        if (!ValueMath.isComparison(operator)) {
            return ValueMath.compute(operator, left, right);
        }
        // Only the literal nil asks whether there is a value.
        boolean isEquality = operator.equals("=") || operator.equals("!=");
        if (isEquality && right.isMissing() && binary.right() instanceof Literal) {
            return new Flag(left.isMissing() == operator.equals("="));
        }
        if (isEquality && left.isMissing() && binary.left() instanceof Literal) {
            return new Flag(right.isMissing() == operator.equals("="));
        }
        if (!(left instanceof Many) && right instanceof Many && !operator.endsWith("~")) {
            return new Flag(ValueMath.matches(ValueMath.mirror(operator), right, left, null));
        }
        return new Flag(ValueMath.matches(operator, left, right, binary.regex()));
    }

    TraceValue value(Attribute attribute) {
        TraceValue value = attribute.intrinsic() != null ? value(attribute.intrinsic()) : switch (attribute.scope()) {
            case "span" -> TraceSpan.find(span.otlp().getAttributesList(), attribute.name());
            case "resource" -> span.resourceAttribute(attribute.name());
            case "event" -> find(event, Span.Event::getAttributesList, attribute.name());
            case "link" -> find(link, Span.Link::getAttributesList, attribute.name());
            case "instrumentation" -> TraceSpan.find(span.scope().getAttributesList(), attribute.name());
            default -> {
                TraceValue own = TraceSpan.find(span.otlp().getAttributesList(), attribute.name());
                yield own == null ? span.resourceAttribute(attribute.name()) : own;
            }
        };
        return value == null ? TraceValue.MISSING : value;
    }

    private static <T> TraceValue find(T owner, Function<T, List<KeyValue>> attributes, String name) {
        return owner == null ? null : TraceSpan.find(attributes.apply(owner), name);
    }

    private static TraceValue hex(ByteString id) {
        return new Text(HexFormat.of().formatHex(id.toByteArray()));
    }

    /** Null when there is no value. */
    TraceValue value(Intrinsic intrinsic) {
        Span otlp = span.otlp();
        TraceSpan root = span.trace.root();
        return switch (intrinsic) {
            case NAME -> new Text(otlp.getName());
            case STATUS -> new TraceValue.Status(otlp.getStatus().getCodeValue());
            case STATUS_MESSAGE -> new Text(otlp.getStatus().getMessage());
            case KIND -> new TraceValue.Kind(otlp.getKindValue());
            case DURATION -> new Elapsed(span.duration());
            case SPAN_ID -> new Text(span.id());
            case PARENT_ID -> new Text(span.parentId());
            case CHILD_COUNT -> new Int(span.childCount);
            case TRACE_ID -> hex(otlp.getTraceId());
            case TRACE_DURATION -> new Elapsed(span.trace.duration());
            case ROOT_NAME -> root == null ? null : new Text(root.otlp().getName());
            case ROOT_SERVICE -> root == null ? null : new Text(root.serviceName());
            case EVENT_NAME -> event == null ? null : new Text(event.getName());
            case EVENT_TIME_SINCE_START -> event == null ? null : new Elapsed(event.getTimeUnixNano() - span.start());
            case LINK_TRACE_ID -> link == null ? null : hex(link.getTraceId());
            case LINK_SPAN_ID -> link == null ? null : hex(link.getSpanId());
            case SCOPE_NAME -> new Text(span.scope().getName());
            case SCOPE_VERSION -> new Text(span.scope().getVersion());
            case NESTED_SET_LEFT -> new Int(span.left);
            case NESTED_SET_RIGHT -> new Int(span.right);
            case NESTED_SET_PARENT -> new Int(span.parent == null ? -1 : span.parent.left);
        };
    }
}
