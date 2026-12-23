package com.tracewayapp.traceway.monitoring;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.ReadWriteSpan;
import io.opentelemetry.sdk.trace.ReadableSpan;
import io.opentelemetry.sdk.trace.SpanProcessor;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Holds back the spans of a running task until the task ends, so a tick that found nothing to do
 * ({@link Monitoring#skipTask}) is dropped together with the statements it ran.
 */
final class TaskFilter implements SpanProcessor {
    static final AttributeKey<Boolean> IDLE = AttributeKey.booleanKey("traceway.task.idle");

    /** A task past this many spans is doing work: its spans are released as they end instead of piling up. */
    static final int HELD_SPAN_LIMIT = 64;

    private static final class HeldTask {
        private List<ReadableSpan> spans = new ArrayList<>();
        private boolean released;
    }

    private final SpanProcessor next;
    private final Map<String, HeldTask> held = new HashMap<>();

    TaskFilter(SpanProcessor next) {
        this.next = next;
    }

    @Override
    public void onStart(Context parent, ReadWriteSpan span) {
        if (isTaskRoot(span)) {
            synchronized (held) {
                held.put(span.getSpanContext().getTraceId(), new HeldTask());
            }
        }
        if (next.isStartRequired()) {
            next.onStart(parent, span);
        }
    }

    @Override
    public void onEnd(ReadableSpan span) {
        release(span).forEach(next::onEnd);
    }

    /** The spans to pass on now that {@code span} has ended. */
    private List<ReadableSpan> release(ReadableSpan span) {
        boolean root = isTaskRoot(span);
        synchronized (held) {
            String trace = span.getSpanContext().getTraceId();
            HeldTask task = held.get(trace);
            if (task == null || task.released && !root) {
                return List.of(span);
            }
            if (root) {
                held.remove(trace);
                if (!task.released && isIdle(span)) {
                    return List.of();
                }
                task.spans.add(span);
                return task.spans;
            }
            task.spans.add(span);
            if (task.spans.size() < HELD_SPAN_LIMIT) {
                return List.of();
            }
            List<ReadableSpan> spans = task.spans;
            task.spans = new ArrayList<>();
            task.released = true;
            return spans;
        }
    }

    private static boolean isTaskRoot(ReadableSpan span) {
        return !span.getParentSpanContext().isValid() && span.getKind() == SpanKind.CONSUMER;
    }

    private static boolean isIdle(ReadableSpan span) {
        return Boolean.TRUE.equals(span.getAttribute(IDLE))
                && span.toSpanData().getStatus().getStatusCode() != StatusCode.ERROR;
    }

    @Override
    public boolean isStartRequired() {
        return true;
    }

    @Override
    public boolean isEndRequired() {
        return true;
    }

    @Override
    public CompletableResultCode shutdown() {
        return next.shutdown();
    }

    @Override
    public CompletableResultCode forceFlush() {
        return next.forceFlush();
    }
}
