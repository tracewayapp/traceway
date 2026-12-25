package com.tracewayapp.traceway.monitoring;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Scope;

/**
 * A span opened by {@link Monitoring#startSpan}, current on this thread until it is closed. Close it on the thread
 * that opened it.
 */
public final class TracedSpan implements AutoCloseable {
    static final TracedSpan NONE = new TracedSpan(Span.getInvalid(), Scope.noop());

    private final Span span;
    private final Scope scope;

    TracedSpan(Span span, Scope scope) {
        this.span = span;
        this.scope = scope;
    }

    /** {@code traceway.SetAttribute(spanCtx, key, value)}. Traceway shows every attribute as text, as Go sends it. */
    public TracedSpan set(String key, Object value) {
        span.setAttribute(key, String.valueOf(value));
        return this;
    }

    @Override
    public void close() {
        scope.close();
        span.end();
    }
}
