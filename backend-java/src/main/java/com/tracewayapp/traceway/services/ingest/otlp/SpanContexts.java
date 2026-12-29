package com.tracewayapp.traceway.services.ingest.otlp;

import com.google.protobuf.InvalidProtocolBufferException;
import com.tracewayapp.traceway.repositories.telemetry.SpanContext;
import io.opentelemetry.proto.trace.v1.ResourceSpans;
import io.opentelemetry.proto.trace.v1.ScopeSpans;
import java.nio.ByteBuffer;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Remembers the last resources and scopes: a program sends the same ones with every upload, and to spell them takes long. */
final class SpanContexts {
    private static final int REMEMBERED = 512;
    private static final int LONGEST = 16 << 10;

    private static final Map<Envelopes, SpanContext> CONTEXTS = new ConcurrentHashMap<>();

    private record Envelopes(ByteBuffer resource, ByteBuffer scope) {}

    private SpanContexts() {}

    /**
     * @param resource a {@link ResourceSpans} without its scopes, as protobuf
     * @param scope    a {@link ScopeSpans} without its spans
     */
    static SpanContext of(byte[] resource, byte[] scope) throws InvalidProtocolBufferException {
        Envelopes envelopes = new Envelopes(ByteBuffer.wrap(resource), ByteBuffer.wrap(scope));
        SpanContext known = CONTEXTS.get(envelopes);
        if (known != null) {
            return known;
        }
        SpanContext context = new SpanContext(ResourceSpans.parseFrom(resource), ScopeSpans.parseFrom(scope));
        if (resource.length + scope.length <= LONGEST) {
            if (CONTEXTS.size() >= REMEMBERED) {
                CONTEXTS.clear();
            }
            CONTEXTS.put(envelopes, context);
        }
        return context;
    }
}
