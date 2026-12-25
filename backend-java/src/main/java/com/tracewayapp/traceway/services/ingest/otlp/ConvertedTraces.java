package com.tracewayapp.traceway.services.ingest.otlp;

import com.tracewayapp.traceway.models.telemetry.AiTrace;
import com.tracewayapp.traceway.models.telemetry.Endpoint;
import com.tracewayapp.traceway.models.telemetry.ExceptionStackTrace;
import com.tracewayapp.traceway.models.telemetry.Task;
import com.tracewayapp.traceway.repositories.telemetry.SpanWrite;
import com.tracewayapp.traceway.services.ingest.Healthchecks.SpanKey;
import com.tracewayapp.traceway.services.ingest.IngestPermission;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * The rows of one trace export.
 *
 * @param invalidSpans how many spans have ids that OTLP does not allow
 */
record ConvertedTraces(
        List<SpanWrite> spans,
        List<Endpoint> endpoints,
        List<Task> tasks,
        List<ExceptionStackTrace> exceptions,
        List<AiTrace> aiTraces,
        List<AiSpan.Conversation> conversations,
        long invalidSpans) {
    ConvertedTraces withRequests(List<SpanWrite> keptSpans, List<Endpoint> keptEndpoints) {
        return new ConvertedTraces(keptSpans, keptEndpoints, tasks, exceptions, aiTraces, conversations, invalidSpans);
    }

    ConvertedTraces permitted(IngestPermission permission) {
        List<ExceptionStackTrace> kept = permission.exceptions() ? exceptions : List.of();
        return permission.data()
                ? new ConvertedTraces(spans, endpoints, tasks, kept, aiTraces, conversations, invalidSpans)
                : new ConvertedTraces(List.of(), List.of(), List.of(), kept, List.of(), List.of(), invalidSpans);
    }

    /** Without the rows made from these spans. The spans themselves stay. */
    ConvertedTraces withoutRowsOf(Set<SpanKey> refused) {
        if (refused.isEmpty()) {
            return this;
        }
        List<AiTrace> calls = filter(aiTraces, row -> !refused.contains(new SpanKey(row.traceId(), row.spanId())));
        Set<String> stored = calls.stream().map(AiTrace::storageKey).collect(Collectors.toSet());
        return new ConvertedTraces(spans,
                filter(endpoints, row -> !refused.contains(new SpanKey(row.traceId(), row.spanId()))),
                filter(tasks, row -> !refused.contains(new SpanKey(row.traceId(), row.spanId()))),
                filter(exceptions, row -> !refused.contains(new SpanKey(row.traceId(), row.spanId()))), calls,
                filter(conversations, conversation -> stored.contains(conversation.storageKey())), invalidSpans);
    }

    private static <T> List<T> filter(List<T> rows, Predicate<T> kept) {
        return rows.stream().filter(kept).toList();
    }

    int count() {
        return spans.size() + endpoints.size() + tasks.size() + exceptions.size() + aiTraces.size();
    }
}
