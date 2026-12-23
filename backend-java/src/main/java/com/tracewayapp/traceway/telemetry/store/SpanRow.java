package com.tracewayapp.traceway.telemetry.store;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.google.protobuf.ByteString;
import com.tracewayapp.traceway.json.GoJson;
import io.opentelemetry.proto.common.v1.AnyValue;
import io.opentelemetry.proto.common.v1.InstrumentationScope;
import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.proto.resource.v1.Resource;
import io.opentelemetry.proto.trace.v1.Span;
import io.opentelemetry.proto.trace.v1.Status;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** One span ready for storage, whatever the store ({@code shared.OtelSpanRow}). */
public final class SpanRow {
    private static final String NATIVE_SPAN_ID = "traceway.native.span_id";
    private static final String NATIVE_PARENT_SPAN_ID = "traceway.native.parent_span_id";

    private final SpanWrite span;
    private final Span source;
    private final SpanContext context;
    private final Instant recordedAt;
    private final Map<String, String> attributes;

    /** A span the store refuses before writing anything. */
    public static final class InvalidSpanException extends Exception {
        InvalidSpanException(String message) {
            super(message);
        }
    }

    private SpanRow(SpanWrite span, Span source, SpanContext context, Map<String, String> attributes) {
        this.span = span;
        this.source = source;
        this.context = context;
        this.attributes = attributes;
        this.recordedAt = SpanTimes.isStorable(source.getStartTimeUnixNano())
                ? SpanTimes.toInstant(source.getStartTimeUnixNano()) : Instant.now();
    }

    public static SpanRow of(SpanWrite span) throws InvalidSpanException {
        byte[] traceId = decodeHex(span.traceId());
        if (traceId == null || traceId.length != 16 || isZero(traceId)) {
            throw new InvalidSpanException("invalid trace ID \"" + span.traceId() + "\"");
        }
        if (span.otlp() == null) {
            return ofNative(span, traceId);
        }
        byte[] spanId = decodeHex(span.spanId());
        if (spanId == null || spanId.length != 8) {
            throw new InvalidSpanException("invalid span ID \"" + span.spanId() + "\"");
        }
        return new SpanRow(span, span.otlp(), span.context() == null ? SpanContext.NONE : span.context(),
                AttributeText.strings(span.otlp().getAttributesList()));
    }

    /** Builds an OTLP payload from the span's fields, so every stored span can be returned in the same format. */
    private static SpanRow ofNative(SpanWrite span, byte[] traceId) throws InvalidSpanException {
        Span.Builder source = Span.newBuilder()
                .setTraceId(ByteString.copyFrom(traceId))
                .setSpanId(ByteString.copyFrom(otlpSpanId(span.spanId())))
                .setName(span.name())
                .setKindValue(span.spanKind())
                .setStartTimeUnixNano(SpanTimes.toNanos(span.startTime()))
                .setEndTimeUnixNano(SpanTimes.toNanos(span.startTime()) + span.duration());
        if (span.statusCode() != 0) {
            source.setStatus(Status.newBuilder().setCodeValue(span.statusCode()));
        }
        if (!span.parentSpanId().isEmpty()) {
            source.setParentSpanId(ByteString.copyFrom(otlpSpanId(span.parentSpanId())));
        }
        Map<String, String> attributes = span.attributes() == null ? new TreeMap<>() : new TreeMap<>(span.attributes());
        attributes.forEach((key, value) -> {
            if (!key.equals(NATIVE_SPAN_ID) && !key.equals(NATIVE_PARENT_SPAN_ID)) {
                source.addAttributes(attribute(key, value));
            }
        });
        if (span.spanId().length() == 32) {
            source.addAttributes(attribute(NATIVE_SPAN_ID, span.spanId()));
        }
        if (span.parentSpanId().length() == 32) {
            source.addAttributes(attribute(NATIVE_PARENT_SPAN_ID, span.parentSpanId()));
        }
        AttributeText.normalize(attributes);
        return new SpanRow(span, source.build(), nativeContext(span), attributes);
    }

    private static SpanContext nativeContext(SpanWrite span) {
        if (span.context() != null) {
            return span.context();
        }
        Resource.Builder resource = Resource.newBuilder();
        if (!span.serviceName().isEmpty()) {
            resource.addAttributes(attribute("service.name", span.serviceName()));
        }
        return SpanContext.ofNative(resource.build(), InstrumentationScope.newBuilder().setName(span.scopeName()).build());
    }

    private static KeyValue attribute(String key, String value) {
        return KeyValue.newBuilder().setKey(key).setValue(AnyValue.newBuilder().setStringValue(value)).build();
    }

    /**
     * Native ids are UUIDs and stay unchanged in Traceway's API. OTLP requires eight-byte span ids, so the payload uses
     * this stable, domain-separated mapping for both ends of an edge.
     */
    private static byte[] otlpSpanId(String id) throws InvalidSpanException {
        byte[] raw = decodeHex(id);
        if (raw == null || (raw.length != 8 && raw.length != 16) || isZero(raw)) {
            throw new InvalidSpanException("invalid span ID \"" + id + "\"");
        }
        if (raw.length == 8) {
            return raw;
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update("traceway.native.span-id.v1:".getBytes(StandardCharsets.US_ASCII));
            byte[] mapped = Arrays.copyOf(digest.digest(raw), 8);
            if (isZero(mapped)) {
                mapped[7] = 1;
            }
            return mapped;
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] decodeHex(String text) {
        try {
            return HexFormat.of().parseHex(text);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static boolean isZero(byte[] bytes) {
        for (byte b : bytes) {
            if (b != 0) {
                return false;
            }
        }
        return true;
    }

    public SpanWrite span() {
        return span;
    }

    public Span source() {
        return source;
    }

    public SpanContext context() {
        return context;
    }

    /** The span's start, or the ingest time when the start is missing or cannot be stored. */
    public Instant recordedAt() {
        return recordedAt;
    }

    public Map<String, String> attributes() {
        return attributes;
    }

    public byte[] payload() {
        return context.payload(source.toByteArray());
    }

    /** The events as the JSON text every store keeps. */
    public String eventsJson() {
        if (source.getEventsCount() == 0) {
            return "[]";
        }
        List<EventText> events = new ArrayList<>(source.getEventsCount());
        for (Span.Event event : source.getEventsList()) {
            events.add(new EventText(new BigInteger(Long.toUnsignedString(event.getTimeUnixNano())), event.getName(),
                    AttributeText.typed(event.getAttributesList()), Integer.toUnsignedLong(event.getDroppedAttributesCount())));
        }
        return GoJson.encodeString(events);
    }

    /** The links as the JSON text every store keeps. */
    public String linksJson() {
        if (source.getLinksCount() == 0) {
            return "[]";
        }
        List<LinkText> links = new ArrayList<>(source.getLinksCount());
        for (Span.Link link : source.getLinksList()) {
            links.add(new LinkText(HexFormat.of().formatHex(link.getTraceId().toByteArray()),
                    HexFormat.of().formatHex(link.getSpanId().toByteArray()), link.getTraceState(),
                    Integer.toUnsignedLong(link.getFlags()), AttributeText.typed(link.getAttributesList()),
                    Integer.toUnsignedLong(link.getDroppedAttributesCount())));
        }
        return GoJson.encodeString(links);
    }

    private record EventText(
            @JsonProperty("time_unix_nano") BigInteger timeUnixNano,
            String name,
            Map<String, Object> attributes,
            @JsonProperty("dropped_attributes_count") long droppedAttributesCount) {}

    private record LinkText(
            @JsonProperty("trace_id") String traceId,
            @JsonProperty("span_id") String spanId,
            @JsonProperty("trace_state") String traceState,
            long flags,
            Map<String, Object> attributes,
            @JsonProperty("dropped_attributes_count") long droppedAttributesCount) {}
}
