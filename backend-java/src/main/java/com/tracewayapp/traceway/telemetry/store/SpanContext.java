package com.tracewayapp.traceway.telemetry.store;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.protobuf.CodedOutputStream;
import com.google.protobuf.MessageOrBuilder;
import com.google.protobuf.WireFormat;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.util.ProtoJson;
import io.opentelemetry.proto.common.v1.InstrumentationScope;
import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.proto.resource.v1.Resource;
import io.opentelemetry.proto.trace.v1.ResourceSpans;
import io.opentelemetry.proto.trace.v1.ScopeSpans;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The resource and scope the spans of one {@code ScopeSpans} share. Both are encoded once and reused by every span row
 * of the group, as columns and as the envelopes of the lossless payload.
 */
public final class SpanContext {
    /** The context of a span whose sender named neither. */
    public static final SpanContext NONE = new SpanContext(ResourceSpans.getDefaultInstance(), ScopeSpans.getDefaultInstance());

    private final Resource resource;
    private final InstrumentationScope scope;
    private final String resourceSchemaUrl;
    private final String scopeSchemaUrl;
    private final byte[] resourceEnvelope;
    private final byte[] scopeEnvelope;
    private final String resourceJson;
    private final String scopeJson;

    public SpanContext(ResourceSpans resourceSpans, ScopeSpans scopeSpans) {
        this.resource = resourceSpans.getResource();
        this.scope = scopeSpans.getScope();
        this.resourceSchemaUrl = resourceSpans.getSchemaUrl();
        this.scopeSchemaUrl = scopeSpans.getSchemaUrl();
        this.resourceEnvelope = resourceSpans.toBuilder().clearScopeSpans().build().toByteArray();
        this.scopeEnvelope = scopeSpans.toBuilder().clearSpans().build().toByteArray();
        this.resourceJson = metadataJson(resource, resource.getAttributesList());
        this.scopeJson = metadataJson(scope, scope.getAttributesList());
    }

    public static SpanContext ofNative(Resource resource, InstrumentationScope scope) {
        return new SpanContext(ResourceSpans.newBuilder().setResource(resource).build(),
                ScopeSpans.newBuilder().setScope(scope).build());
    }

    public Resource resource() {
        return resource;
    }

    public String scopeVersion() {
        return scope.getVersion();
    }

    public String resourceSchemaUrl() {
        return resourceSchemaUrl;
    }

    public String scopeSchemaUrl() {
        return scopeSchemaUrl;
    }

    public String resourceJson() {
        return resourceJson;
    }

    public String scopeJson() {
        return scopeJson;
    }

    /** The {@code ResourceSpans} without its spans. */
    public byte[] resourceEnvelope() {
        return resourceEnvelope;
    }

    /** The {@code ScopeSpans} without its spans. */
    public byte[] scopeEnvelope() {
        return scopeEnvelope;
    }

    /** The {@code ResourceSpans} holding exactly this span, as OTLP protobuf. */
    public byte[] payload(byte[] span) {
        return payload(resourceEnvelope, scopeEnvelope, span);
    }

    /** Puts a span back between the envelopes it was stored next to. */
    public static byte[] payload(byte[] resourceEnvelope, byte[] scopeEnvelope, byte[] span) {
        int scopeSize = scopeEnvelope.length
                + CodedOutputStream.computeTagSize(ScopeSpans.SPANS_FIELD_NUMBER)
                + CodedOutputStream.computeUInt32SizeNoTag(span.length) + span.length;
        int size = resourceEnvelope.length
                + CodedOutputStream.computeTagSize(ResourceSpans.SCOPE_SPANS_FIELD_NUMBER)
                + CodedOutputStream.computeUInt32SizeNoTag(scopeSize) + scopeSize;
        byte[] payload = new byte[size];
        CodedOutputStream out = CodedOutputStream.newInstance(payload);
        try {
            out.writeRawBytes(resourceEnvelope);
            out.writeTag(ResourceSpans.SCOPE_SPANS_FIELD_NUMBER, WireFormat.WIRETYPE_LENGTH_DELIMITED);
            out.writeUInt32NoTag(scopeSize);
            out.writeRawBytes(scopeEnvelope);
            out.writeTag(ScopeSpans.SPANS_FIELD_NUMBER, WireFormat.WIRETYPE_LENGTH_DELIMITED);
            out.writeUInt32NoTag(span.length);
            out.writeRawBytes(span);
            out.checkNoSpaceLeft();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return payload;
    }

    /** The protobuf JSON of a resource or scope with its attributes flattened to a plain object. */
    private static String metadataJson(MessageOrBuilder message, List<KeyValue> attributes) {
        try {
            Map<String, Object> fields = new TreeMap<>();
            ((ObjectNode) GoJson.tree(ProtoJson.write(message))).properties()
                    .forEach(field -> fields.put(field.getKey(), field.getValue()));
            fields.put("attributes", AttributeText.typed(attributes));
            return GoJson.encodeString(fields);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
