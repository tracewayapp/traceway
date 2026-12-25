package com.tracewayapp.traceway.services.telemetry;

import com.tracewayapp.traceway.dto.telemetry.OccurrenceResponse;
import com.tracewayapp.traceway.dto.telemetry.ReportedMessageResponse;
import com.tracewayapp.traceway.dto.telemetry.ThrownExceptionResponse;
import com.tracewayapp.traceway.models.telemetry.ExceptionStackTrace;
import com.tracewayapp.traceway.models.telemetry.Span;
import com.tracewayapp.traceway.models.telemetry.SpanGraph;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.repositories.telemetry.ExceptionReads;
import com.tracewayapp.traceway.repositories.telemetry.SpanGraphs;
import com.tracewayapp.traceway.repositories.telemetry.SpanLookup;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Service;

/** Reads what happened during one request or one run of a task: its spans, and what was thrown and reported on them. */
@Service
class OccurrenceReader {
    private final SpanGraphs spanGraphs;
    private final ExceptionReads exceptionReads;

    OccurrenceReader(SpanGraphs spanGraphs, ExceptionReads exceptionReads) {
        this.spanGraphs = spanGraphs;
        this.exceptionReads = exceptionReads;
    }

    OccurrenceResponse read(SpanLookup occurrence) {
        SpanGraph graph = graph(occurrence);
        List<ExceptionStackTrace> reported = reported(occurrence, graph.spans());
        return new OccurrenceResponse(graph.status(), graph.spans(), !graph.spans().isEmpty(),
                reported.stream().filter(exception -> !exception.isMessage()).findFirst().map(ThrownExceptionResponse::of)
                        .orElse(null),
                reported.stream().filter(ExceptionStackTrace::isMessage).map(ReportedMessageResponse::of).toList());
    }

    private SpanGraph graph(SpanLookup occurrence) {
        try (var _ = Monitoring.startSpan("loading spans")) {
            return spanGraphs.under(occurrence);
        }
    }

    private List<ExceptionStackTrace> reported(SpanLookup occurrence, List<Span> spans) {
        try (var _ = Monitoring.startSpan("loading exceptions")) {
            if (occurrence.traceId().isEmpty()) {
                return List.of();
            }
            Set<String> subtree = new HashSet<>(Set.of(occurrence.spanId()));
            spans.forEach(span -> subtree.add(span.spanId()));
            return exceptionReads.ofTrace(occurrence.projectId(), occurrence.traceId(), occurrence.recordedAt()).stream()
                    .filter(exception -> subtree.contains(exception.spanId())).toList();
        }
    }
}
