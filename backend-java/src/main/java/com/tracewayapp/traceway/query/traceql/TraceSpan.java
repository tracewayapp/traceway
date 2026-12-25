package com.tracewayapp.traceway.query.traceql;

import com.google.protobuf.InvalidProtocolBufferException;
import com.tracewayapp.traceway.repositories.telemetry.AttributeText;
import com.tracewayapp.traceway.repositories.telemetry.SpanTimes;
import io.opentelemetry.proto.common.v1.AnyValue;
import io.opentelemetry.proto.common.v1.InstrumentationScope;
import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.proto.resource.v1.Resource;
import io.opentelemetry.proto.trace.v1.ResourceSpans;
import io.opentelemetry.proto.trace.v1.Span;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** A decoded span and its place in the trace, which {@link Trace} fills in. */
final class TraceSpan {
    static final String SERVICE_NAME = "service.name";

    private final Resource resource;
    private final InstrumentationScope scope;
    private final Span otlp;
    /**
     * The ids Traceway knows the span by. The payload of a native span holds them hashed to the eight bytes OTLP allows.
     */
    private final String id;
    private final String parentId;

    Trace trace;
    TraceSpan parent;
    int childCount;
    /** The position among the spans of the trace. */
    int order;
    /**
     * The place in the trace as a nested set: a walk through the tree numbers each span on the way in and on the way out, so
     * the numbers of its descendants lie between its own two.
     */
    int left;
    int right;

    TraceSpan(Resource resource, InstrumentationScope scope, Span otlp, String id, String parentId) {
        this.resource = resource;
        this.scope = scope;
        this.otlp = otlp;
        this.id = id;
        this.parentId = parentId;
    }

    static TraceSpan decode(StoredSpan stored) {
        String name = "span " + stored.spanId() + " of trace " + stored.traceId();
        ResourceSpans payload;
        try {
            payload = ResourceSpans.parseFrom(stored.payload());
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalStateException(name + ": " + e.getMessage(), e);
        }
        if (payload.getScopeSpansCount() != 1 || payload.getScopeSpans(0).getSpansCount() != 1) {
            throw new IllegalStateException(name + ": the stored payload does not hold one span");
        }
        var scopeSpans = payload.getScopeSpans(0);
        return new TraceSpan(payload.getResource(), scopeSpans.getScope(), scopeSpans.getSpans(0), stored.spanId(), stored.parentSpanId());
    }

    String id() {
        return id;
    }

    /** Empty for a root. */
    String parentId() {
        return parentId;
    }

    Span otlp() {
        return otlp;
    }

    Resource resource() {
        return resource;
    }

    InstrumentationScope scope() {
        return scope;
    }

    /** Unsigned nanoseconds since 1970, as is {@link #end}. */
    long start() {
        return otlp.getStartTimeUnixNano();
    }

    long end() {
        return otlp.getEndTimeUnixNano();
    }

    long duration() {
        return SpanTimes.duration(start(), end());
    }

    /** Null when the span lacks the attribute; one stored without a value is {@link TraceValue#MISSING}. */
    static TraceValue find(List<KeyValue> attributes, String key) {
        // The ids steer symbolication at ingest and are shown nowhere.
        if (key.equals(AttributeText.DEBUG_IDS)) {
            return null;
        }
        // The readable columns keep the last of a repeated key.
        for (int i = attributes.size() - 1; i >= 0; i--) {
            if (attributes.get(i).getKey().equals(key)) {
                return TraceValue.of(attributes.get(i).getValue());
            }
        }
        return null;
    }

    TraceValue resourceAttribute(String key) {
        if (key.equals(SERVICE_NAME)) {
            // Ingest takes the first one that is a string for the service column.
            for (KeyValue attribute : resource.getAttributesList()) {
                if (attribute.getKey().equals(key) && attribute.getValue().getValueCase() == AnyValue.ValueCase.STRING_VALUE) {
                    return new TraceValue.Text(attribute.getValue().getStringValue());
                }
            }
        }
        return find(resource.getAttributesList(), key);
    }

    String serviceName() {
        return resourceAttribute(SERVICE_NAME) instanceof TraceValue.Text(String name) ? name : "";
    }

    /**
     * Whether the resource or the span has every tag, and nothing that contradicts it. Only strings count: bytes or a
     * structure may show as the same text.
     */
    boolean hasTags(Map<String, String> tags) {
        return tags.entrySet().stream().allMatch(tag -> {
            boolean isService = tag.getKey().equals("server_name");
            String key = isService ? SERVICE_NAME : tag.getKey();
            List<AnyValue> values = new ArrayList<>(valuesOf(resource.getAttributesList(), key));
            if (!isService) {
                values.addAll(valuesOf(otlp.getAttributesList(), key));
            }
            return !values.isEmpty() && values.stream().allMatch(value ->
                value.getValueCase() == AnyValue.ValueCase.STRING_VALUE && value.getStringValue().equals(tag.getValue()));
        });
    }

    private static List<AnyValue> valuesOf(List<KeyValue> attributes, String key) {
        return attributes.stream().filter(attribute -> attribute.getKey().equals(key)).map(KeyValue::getValue).toList();
    }
}
