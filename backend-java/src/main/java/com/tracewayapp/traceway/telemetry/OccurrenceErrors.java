package com.tracewayapp.traceway.telemetry;

import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.telemetry.model.ExceptionStackTrace;
import com.tracewayapp.traceway.telemetry.read.ExceptionReads;
import com.tracewayapp.traceway.telemetry.read.Span;
import com.tracewayapp.traceway.telemetry.read.SpanLookup;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** What was thrown and what was reported while a request or a task ran: on its own span or on one below. */
record OccurrenceErrors(ThrownException exception, List<Message> messages) {
    record ThrownException(String exceptionHash, String stackTrace, String recordedAt) {
        static ThrownException of(ExceptionStackTrace exception) {
            return new ThrownException(exception.exceptionHash(), exception.stackTrace(), Requests.seconds(exception.recordedAt()));
        }
    }

    record Message(UUID id, String exceptionHash, String stackTrace, String recordedAt, @OmitEmpty Map<String, String> attributes) {}

    /** The first exception and every message. */
    static OccurrenceErrors under(ExceptionReads exceptionReads, SpanLookup occurrence, List<Span> spans) {
        if (occurrence.traceId().isEmpty()) {
            return new OccurrenceErrors(null, List.of());
        }
        Set<String> subtree = new HashSet<>(Set.of(occurrence.spanId()));
        spans.forEach(span -> subtree.add(span.spanId()));
        List<ExceptionStackTrace> own = exceptionReads
                .ofTrace(occurrence.projectId(), occurrence.traceId(), occurrence.recordedAt()).stream()
                .filter(exception -> subtree.contains(exception.spanId())).toList();
        return new OccurrenceErrors(
                own.stream().filter(exception -> !exception.isMessage()).findFirst().map(ThrownException::of).orElse(null),
                own.stream().filter(ExceptionStackTrace::isMessage).map(message -> new Message(message.id(), message.exceptionHash(),
                        message.stackTrace(), Requests.seconds(message.recordedAt()), message.attributes())).toList());
    }
}
