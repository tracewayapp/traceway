package com.tracewayapp.traceway.services.ingest.otlp;

import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.proto.trace.v1.Span;
import io.opentelemetry.proto.trace.v1.Span.SpanKind;
import io.opentelemetry.proto.trace.v1.SpanFlags;
import java.util.List;
import java.util.Set;
import java.util.function.UnaryOperator;

/** Decides which spans become an endpoint request, a task run or an AI trace of the dashboard. */
final class SpanClassifier {
    /** What a span is promoted to, with the {@code trace_type} an exception recorded on it gets. */
    enum Entity {
        NONE(""), ENDPOINT("endpoint"), TASK("task"), AI_TRACE("ai_trace");

        private final String traceType;

        Entity(String traceType) {
            this.traceType = traceType;
        }

        String traceType() {
            return traceType;
        }
    }

    static final String CONSOLE_COMMAND = "console.command";
    static final String OPENINFERENCE_KIND = "openinference.span.kind";
    static final String GEN_AI = "gen_ai.";
    private static final Set<String> HTTP_ATTRIBUTES = Set.of("http.request.method", "http.method", "http.route", "url.path");
    private static final int REMOTE_KNOWN = SpanFlags.SPAN_FLAGS_CONTEXT_HAS_IS_REMOTE_MASK_VALUE;
    private static final int REMOTE = SpanFlags.SPAN_FLAGS_CONTEXT_IS_REMOTE_MASK_VALUE;
    /** Bounds the walk when malformed input makes the parent chain a cycle. */
    private static final int MAX_DEPTH = 64;

    private SpanClassifier() {}

    /** @param parentOf the parent of a span if it is in the same batch, else null */
    static Entity classify(Span span, UnaryOperator<Span> parentOf) {
        List<KeyValue> attributes = span.getAttributesList();
        boolean internal = span.getKind() == SpanKind.SPAN_KIND_INTERNAL;
        // Honeycomb's browser SDK stamps page context (url.path) on every span, the zero-length INTERNAL spans of its
        // error instrumentation included. Those must become exceptions, not endpoints.
        if (internal && hasException(attributes)) {
            return Entity.NONE;
        }
        boolean internalRoot = internal && span.getParentSpanId().isEmpty();
        if ((isHttpServer(span) && isEntryPoint(span, parentOf)) || (internalRoot && isHttp(attributes))) {
            return Entity.ENDPOINT;
        }
        // Console instrumentations emit a root INTERNAL span with console.command; only a root is a run of its own.
        if (span.getKind() == SpanKind.SPAN_KIND_CONSUMER
                || (internalRoot && !Attributes.string(attributes, CONSOLE_COMMAND).isEmpty())) {
            return Entity.TASK;
        }
        return isModelCall(attributes) ? Entity.AI_TRACE : Entity.NONE;
    }

    /**
     * An HTTP SERVER span is a request of its own unless a local span above it already is one (Next.js under the HTTP
     * instrumentation). The walk stays inside the process: it stops at a remote parent and at a CLIENT or PRODUCER span,
     * the calling side. A plain wrapper span does not make the request nested, and a missing parent has an unknown kind,
     * so it cannot suppress an entry point.
     */
    private static boolean isEntryPoint(Span span, UnaryOperator<Span> parentOf) {
        Span current = span;
        for (int depth = 0; depth < MAX_DEPTH; depth++) {
            if (current.getParentSpanId().isEmpty() || hasRemoteParent(current.getFlags())) {
                return true;
            }
            Span parent = parentOf.apply(current);
            if (parent == null || parent.getKind() == SpanKind.SPAN_KIND_CLIENT
                    || parent.getKind() == SpanKind.SPAN_KIND_PRODUCER) {
                return true;
            }
            if (isHttpServer(parent)) {
                return false;
            }
            current = parent;
        }
        return true;
    }

    /** Whether the flags of a span say that its parent is one of another process. */
    static boolean hasRemoteParent(int flags) {
        return (flags & REMOTE_KNOWN) != 0 && (flags & REMOTE) != 0;
    }

    private static boolean isHttpServer(Span span) {
        return span.getKind() == SpanKind.SPAN_KIND_SERVER && isHttp(span.getAttributesList());
    }

    private static boolean isHttp(List<KeyValue> attributes) {
        return attributes.stream().anyMatch(attribute -> HTTP_ATTRIBUTES.contains(attribute.getKey()));
    }

    private static boolean isModelCall(List<KeyValue> attributes) {
        boolean genAi = false;
        for (KeyValue attribute : attributes) {
            if (attribute.getKey().equals(OPENINFERENCE_KIND) && !attribute.getValue().getStringValue().isEmpty()) {
                // Emitters of both conventions put gen_ai.* on agent and tool spans too.
                return attribute.getValue().getStringValue().equals("LLM");
            }
            genAi |= attribute.getKey().startsWith(GEN_AI);
        }
        return genAi;
    }

    static boolean hasException(List<KeyValue> attributes) {
        return !Attributes.string(attributes, ExceptionAttributes.TYPE).isEmpty()
                || !Attributes.string(attributes, ExceptionAttributes.MESSAGE).isEmpty()
                || !Attributes.string(attributes, ExceptionAttributes.STACK_TRACE).isEmpty();
    }

    static boolean carriesException(Span span) {
        return span.getEventsList().stream().anyMatch(event -> event.getName().equals("exception"))
                || hasException(span.getAttributesList());
    }
}
