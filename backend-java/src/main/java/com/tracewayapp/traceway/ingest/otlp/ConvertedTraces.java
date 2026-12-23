package com.tracewayapp.traceway.ingest.otlp;

import com.tracewayapp.traceway.telemetry.model.AiTrace;
import com.tracewayapp.traceway.telemetry.model.Endpoint;
import com.tracewayapp.traceway.telemetry.model.ExceptionStackTrace;
import com.tracewayapp.traceway.telemetry.model.Task;
import com.tracewayapp.traceway.telemetry.store.SpanWrite;

import java.util.List;

/** The rows of one trace export. {@code invalidSpans} counts the spans whose ids OTLP does not allow. */
record ConvertedTraces(
        List<SpanWrite> spans,
        List<Endpoint> endpoints,
        List<Task> tasks,
        List<ExceptionStackTrace> exceptions,
        List<AiTrace> aiTraces,
        List<AiSpan.Conversation> conversations,
        long invalidSpans) {}
