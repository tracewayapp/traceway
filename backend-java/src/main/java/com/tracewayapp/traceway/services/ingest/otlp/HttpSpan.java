package com.tracewayapp.traceway.services.ingest.otlp;

import com.tracewayapp.traceway.models.telemetry.Endpoint;
import com.tracewayapp.traceway.util.Strings;
import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.proto.trace.v1.Span;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalLong;

/** Reads one HTTP request from a server span, in the current and the older semantic conventions. */
final class HttpSpan {
    static final String IS_STREAM = "traceway.is_stream";
    static final String CONTENT_TYPE = "http.response.header.content-type";

    private HttpSpan() {}

    static Endpoint read(SpanFacts facts, Span span, Map<String, String> scalars) {
        List<KeyValue> attributes = span.getAttributesList();
        int status = (short) firstInteger(attributes, "http.response.status_code", "http.status_code");
        String clientIp = Attributes.string(attributes, "client.address");
        if (clientIp.isEmpty()) {
            clientIp = Attributes.string(attributes, "net.peer.ip");
        }
        return new Endpoint(facts.id(), facts.projectId(), name(attributes, span.getName(), status), facts.duration(),
                facts.recordedAt(), status,
                (int) firstInteger(attributes, "http.response.body.size", "http.response_content_length"), clientIp, scalars,
                facts.source().appVersion(), facts.source().serviceName(), facts.traceId(), facts.spanId(), facts.parentSpanId(),
                isStream(attributes, status), facts.isRoot());
    }

    private static long firstInteger(List<KeyValue> attributes, String key, String olderKey) {
        OptionalLong value = Attributes.integer(attributes, key);
        return value.isPresent() ? value.getAsLong() : Attributes.integer(attributes, olderKey).orElse(0);
    }

    private static String name(List<KeyValue> attributes, String spanName, int status) {
        String route = Attributes.string(attributes, "http.route");
        // Middleware and not-found handlers report a catch-all route for unmatched requests. A concrete route that answers
        // 404 is a deliberate response and keeps its name.
        if (status == 404 && (!route.startsWith("/") || route.chars().allMatch(c -> c == '/' || c == '*'))) {
            return "UNMATCHED";
        }
        String method = Attributes.string(attributes, "http.request.method");
        if (method.isEmpty()) {
            method = Attributes.string(attributes, "http.method");
        }
        if (method.isEmpty()) {
            return spanName;
        }
        String path = route.startsWith("/") ? route : Attributes.string(attributes, "url.path");
        return method + " " + (path.isEmpty() ? spanName : path);
    }

    /** A WebSocket upgrade, server-sent events, or a response the sender marked as a stream. */
    private static boolean isStream(List<KeyValue> attributes, int status) {
        return status == 101 || Attributes.isTrue(attributes, IS_STREAM)
                || Attributes.strings(attributes, CONTENT_TYPE).stream()
                        .anyMatch(type -> Strings.trimSpace(type).toLowerCase(Locale.ROOT).startsWith("text/event-stream"));
    }
}
