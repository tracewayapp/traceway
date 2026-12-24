package com.tracewayapp.traceway.telemetry;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.telemetry.model.AiTrace;
import com.tracewayapp.traceway.telemetry.model.Endpoint;
import com.tracewayapp.traceway.telemetry.model.ExceptionStackTrace;
import com.tracewayapp.traceway.telemetry.model.Task;
import com.tracewayapp.traceway.telemetry.read.AiReads;
import com.tracewayapp.traceway.telemetry.read.EndpointReads;
import com.tracewayapp.traceway.telemetry.read.SpanGraphs;
import com.tracewayapp.traceway.telemetry.read.SpanLookup;
import com.tracewayapp.traceway.telemetry.read.TaskReads;
import com.tracewayapp.traceway.telemetry.read.TelemetryReadException;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Finds the {@link ExceptionOwner} of an exception. */
@Singleton
public final class ExceptionOwners {
    private final AiReads aiReads;
    private final TaskReads taskReads;
    private final EndpointReads endpointReads;
    private final SpanGraphs spanGraphs;

    @Inject
    ExceptionOwners(AiReads aiReads, TaskReads taskReads, EndpointReads endpointReads, SpanGraphs spanGraphs) {
        this.aiReads = aiReads;
        this.taskReads = taskReads;
        this.endpointReads = endpointReads;
        this.spanGraphs = spanGraphs;
    }

    /** Null when the exception stands alone. A convenience on the page, so a failed lookup counts as none. */
    ExceptionOwner of(ExceptionStackTrace exception) {
        try {
            return find(exception.projectId(), exception.traceId(), exception.spanId(), exception.recordedAt());
        } catch (TelemetryReadException e) {
            Log.error("failed to find the related entity of exception " + exception.id(), e);
            return null;
        }
    }

    /** The same from where an exception was recorded; a failed lookup throws. */
    public ExceptionOwner find(UUID projectId, String traceId, String spanId, Instant at) {
        if (traceId.isEmpty() || spanId.isEmpty()) {
            return null;
        }
        List<UUID> project = List.of(projectId);
        // On one span a request goes before a task, and that before an LLM call.
        Map<String, ExceptionOwner> bySpan = new HashMap<>();
        for (AiTrace call : aiReads.ofTrace(traceId, project, at)) {
            bySpan.put(call.spanId(), new ExceptionOwner("ai_trace", call.id(), call.traceName(), 0, call.duration(),
                    call.recordedAt(), traceId));
        }
        for (Task task : taskReads.ofTrace(traceId, project, at)) {
            bySpan.put(task.spanId(), new ExceptionOwner("task", task.id(), task.taskName(), 0, task.duration(), task.recordedAt(),
                    traceId));
        }
        for (Endpoint endpoint : endpointReads.ofTrace(traceId, project, at)) {
            bySpan.put(endpoint.spanId(), new ExceptionOwner("endpoint", endpoint.id(), endpoint.endpoint(), endpoint.statusCode(),
                    endpoint.duration(), endpoint.recordedAt(), traceId));
        }
        if (bySpan.isEmpty()) {
            return null;
        }
        ExceptionOwner own = bySpan.get(spanId);
        if (own != null) {
            return own;
        }
        SpanParents parents = new SpanParents(spanGraphs.parents(List.of(SpanLookup.trace(projectId, traceId, at))));
        return parents.above(spanId).filter(bySpan::containsKey).findFirst().map(bySpan::get).orElse(null);
    }
}
