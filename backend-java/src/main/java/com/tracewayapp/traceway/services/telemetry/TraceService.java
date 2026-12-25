package com.tracewayapp.traceway.services.telemetry;

import com.google.protobuf.InvalidProtocolBufferException;
import com.tracewayapp.traceway.dto.telemetry.SpanAttributesResponse;
import com.tracewayapp.traceway.dto.telemetry.TraceResponse;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.telemetry.GraphStatus;
import com.tracewayapp.traceway.models.telemetry.Span;
import com.tracewayapp.traceway.models.telemetry.SpanGraph;
import com.tracewayapp.traceway.models.telemetry.TraceProject;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.repositories.telemetry.SpanAttributes;
import com.tracewayapp.traceway.repositories.telemetry.SpanGraphs;
import com.tracewayapp.traceway.repositories.telemetry.SpanLookup;
import com.tracewayapp.traceway.repositories.telemetry.SpanReads;
import com.tracewayapp.traceway.util.Strings;
import io.opentelemetry.proto.collector.trace.v1.ExportTraceServiceRequest;
import io.opentelemetry.proto.trace.v1.ResourceSpans;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;

/** One trace with all its spans, and single spans of it. */
@Service
public class TraceService {
    private final SpanGraphs spanGraphs;
    private final SpanReads spanReads;
    private final TraceProjects traceProjects;

    TraceService(SpanGraphs spanGraphs, SpanReads spanReads, TraceProjects traceProjects) {
        this.spanGraphs = spanGraphs;
        this.spanReads = spanReads;
        this.traceProjects = traceProjects;
    }

    public TraceResponse get(int userId, UUID projectId, String id, @Nullable Instant at) {
        String traceId = Strings.toLower(id);
        if (!OtelIds.isTrace(traceId) || at == null) {
            throw ApiException.badRequest("A trace needs a 32 character hexadecimal ID and an RFC 3339 `at` time.");
        }
        List<TraceProject> readable = traceProjects.readable(userId, projectId);
        SpanGraph graph;
        try (var _ = Monitoring.startSpan("loading trace spans")) {
            graph = spanGraphs.trace(readable.stream().map(project -> SpanLookup.trace(project.id(), traceId, at)).toList());
        }
        if (graph.spans().isEmpty() && graph.status().state().equals(GraphStatus.COMPLETE)) {
            throw ApiException.notFound("Trace not found");
        }
        Set<UUID> holding = graph.spans().stream().map(Span::projectId).collect(Collectors.toSet());
        return new TraceResponse(graph.status(), graph.spans(),
                readable.stream().filter(project -> holding.contains(project.id())).toList());
    }

    public SpanAttributesResponse attributes(UUID projectId, String trace, String span, @Nullable Instant at) {
        String traceId = Strings.toLower(trace);
        String spanId = Strings.toLower(span);
        if (!OtelIds.isTrace(traceId) || !OtelIds.isSpan(spanId) || at == null) {
            throw ApiException.badRequest("Span attributes need a 32 character trace ID, a 16 or 32 character span ID"
                    + " and an RFC 3339 `at` time.");
        }
        SpanAttributes found = spanGraphs.attributes(SpanLookup.under(projectId, traceId, spanId, at))
                .orElseThrow(TraceService::noSpan);
        return new SpanAttributesResponse(found.values() == null ? Map.of() : found.values(), found.omitted() != null);
    }

    /** One span as the OTLP request it could have arrived in. */
    public byte[] otlp(UUID projectId, String trace, String span, @Nullable Instant at) {
        String traceId = Strings.toLower(trace);
        String spanId = Strings.toLower(span);
        if (!OtelIds.isTrace(traceId) || !OtelIds.isSpan(spanId)) {
            throw ApiException.badRequest("Invalid OTLP trace/span ID");
        }
        if (at == null) {
            throw ApiException.badRequest("An RFC 3339 `at` time is required: span reads are held to 24 hours either side of it");
        }
        byte[] stored = spanReads.otlp(projectId, traceId, spanId, at).filter(bytes -> bytes.length > 0)
                .orElseThrow(TraceService::noSpan);
        try {
            return ExportTraceServiceRequest.newBuilder().addResourceSpans(ResourceSpans.parseFrom(stored)).build().toByteArray();
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalStateException("the stored span " + spanId + " cannot be read", e);
        }
    }

    private static ApiException noSpan() {
        return ApiException.notFound("Span not found");
    }
}
