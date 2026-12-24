package com.tracewayapp.traceway.monitoring;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.common.AttributesBuilder;
import io.opentelemetry.api.logs.LogRecordBuilder;
import io.opentelemetry.api.logs.Severity;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.ContextKey;
import io.opentelemetry.context.Scope;

import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * The server reporting itself to a Traceway project over OpenTelemetry (Go's {@code app/traceway}). Every call is a
 * cheap no-op until {@code MONITORING_TRACEWAY_URL} is set.
 *
 * <p>The current request or task is found through the thread: statements, {@link #startSpan}, {@link #setAttribute} and
 * {@link #captureOnSpan} belong to the span that is current where they run. Work handed to another thread keeps its
 * parent only through {@link #inherit(Runnable)}.
 */
public final class Monitoring {
    private Monitoring() {}

    private static final AttributeKey<String> EXCEPTION_TYPE = AttributeKey.stringKey("exception.type");
    private static final AttributeKey<String> EXCEPTION_MESSAGE = AttributeKey.stringKey("exception.message");
    private static final AttributeKey<String> EXCEPTION_STACKTRACE = AttributeKey.stringKey("exception.stacktrace");
    private static final AttributeKey<Boolean> IS_MESSAGE = AttributeKey.booleanKey("traceway.is_message");

    private static final ContextKey<AtomicBoolean> IDLE_TASK = ContextKey.named("traceway-idle-task");
    private static final ContextKey<Boolean> WITHOUT_STATEMENTS = ContextKey.named("traceway-without-statements");

    /** Throwables already reported on a span: they pass through more than one place that reports. */
    private static final Set<Throwable> REPORTED = Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

    private static volatile Telemetry current;

    // ---- setup -------------------------------------------------------------------------------------------------

    /**
     * Starts reporting to the project of a connection string. The token is what loop protection looks for.
     *
     * @param serviceName empty for the host name
     * @param version     empty for none
     */
    public static ConnectionString setup(String connectionString, String serviceName, String version) {
        ConnectionString target = ConnectionString.parse(connectionString);
        current = Telemetry.exportingTo(target, System.getenv(), serviceName, version);
        return target;
    }

    /** The version in the manifest of the jar this runs from, empty outside of one. */
    public static String buildVersion() {
        return Objects.requireNonNullElse(Monitoring.class.getPackage().getImplementationVersion(), "");
    }

    /** Installs providers directly, for tests; close the result to restore what was there. */
    static AutoCloseable install(Telemetry telemetry) {
        Telemetry previous = current;
        current = telemetry;
        return () -> current = previous;
    }

    public static boolean enabled() {
        return current != null;
    }

    static Telemetry telemetry() {
        return current;
    }

    public static String serviceName() {
        Telemetry t = current;
        return t == null ? "" : t.serviceName();
    }

    /** Exports what is buffered while still accepting more. */
    public static void flush(Duration limit) {
        Telemetry t = current;
        if (t != null) {
            t.flush(limit);
        }
    }

    /** Exports what is buffered and stops reporting. */
    public static void shutdown(Duration limit) {
        Telemetry t = current;
        if (t != null) {
            t.shutdown(limit);
        }
    }

    // ---- errors ------------------------------------------------------------------------------------------------

    /** {@code traceway.CaptureException}: an issue of its own, not attached to the current request. */
    public static void captureException(Throwable error) {
        captureException(null, error);
    }

    /** As {@link #captureException(Throwable)}, with "{@code context}: " in front of the message. */
    public static void captureException(String context, Throwable error) {
        Telemetry t = current;
        if (t != null && error != null && !REPORTED.contains(error)) {
            String message = described(context, error);
            standalone(t, exceptionAttributes(error, message), message);
        }
    }

    /** {@code traceway.CaptureExceptionContext}: on the current request or task, marking it failed. */
    public static void captureOnSpan(String context, Throwable error) {
        Telemetry t = current;
        if (t == null || error == null || REPORTED.contains(error)) {
            return;
        }
        String message = described(context, error);
        Attributes attributes = exceptionAttributes(error, message);
        Span span = Span.current();
        if (span.isRecording()) {
            addException(span, attributes, message);
        } else {
            standalone(t, attributes, message);
        }
    }

    public static void captureOnSpan(Throwable error) {
        captureOnSpan(null, error);
    }

    /** {@code traceway.CaptureMessage}: stored as a message rather than an exception. */
    public static void captureMessage(String message) {
        Telemetry t = current;
        if (t != null && !message.isEmpty()) {
            standalone(t, Attributes.of(EXCEPTION_MESSAGE, message, IS_MESSAGE, true), message);
        }
    }

    /** Records an error on {@code span}; a later {@link #captureException} of the same throwable is ignored. */
    static void record(Span span, Throwable error) {
        String message = StackTraces.message(error);
        addException(span, exceptionAttributes(error, message), message);
        REPORTED.add(error);
    }

    private static String described(String context, Throwable error) {
        String message = StackTraces.message(error);
        return context == null || context.isEmpty() ? message : context + ": " + message;
    }

    private static Attributes exceptionAttributes(Throwable error, String message) {
        return Attributes.of(EXCEPTION_TYPE, StackTraces.type(error), EXCEPTION_MESSAGE, message,
                EXCEPTION_STACKTRACE, StackTraces.format(error, message));
    }

    private static void addException(Span span, Attributes attributes, String message) {
        span.addEvent("exception", attributes);
        span.setStatus(StatusCode.ERROR, message);
    }

    private static void standalone(Telemetry t, Attributes attributes, String message) {
        Span span = t.tracer().spanBuilder("exception").setNoParent().startSpan();
        addException(span, attributes, message);
        span.end();
    }

    // ---- spans -------------------------------------------------------------------------------------------------

    /**
     * {@code traceway.StartSpan}: a child of the current request or task, current itself until closed. Without a
     * parent there is no span.
     *
     * <pre>{@code
     * try (var span = Monitoring.startSpan("loading logs").set("logs.page", page)) { ... }
     * }</pre>
     */
    public static TracedSpan startSpan(String name) {
        Telemetry t = current;
        if (t == null || !Span.current().getSpanContext().isValid()) {
            return TracedSpan.NONE;
        }
        Span span = t.tracer().spanBuilder(name).startSpan();
        return new TracedSpan(span, span.makeCurrent());
    }

    /** {@code traceway.SetAttribute} on the current request, task or span. */
    public static void setAttribute(String key, Object value) {
        if (current != null) {
            Span.current().setAttribute(key, String.valueOf(value));
        }
    }

    /** Runs {@code work} on another thread as part of the current request or task. */
    public static Runnable inherit(Runnable work) {
        return current == null ? work : Context.current().wrap(work);
    }

    public static <T> Supplier<T> inherit(Supplier<T> work) {
        return current == null ? work : Context.current().wrapSupplier(work);
    }

    public static <T> Callable<T> inherit(Callable<T> work) {
        return current == null ? work : Context.current().wrap(work);
    }

    /** {@code traceway.WithoutStatementSpans}: keeps database statements out of the trace until closed. */
    public static Scope withoutStatements() {
        return current == null ? Scope.noop() : Context.current().with(WITHOUT_STATEMENTS, true).makeCurrent();
    }

    /** {@code traceway.StatementParent}: the context a database statement hangs under, or none. */
    static Optional<Context> statementParent() {
        Context context = Context.current();
        boolean traced = current != null && context.get(WITHOUT_STATEMENTS) == null
                && Span.fromContext(context).getSpanContext().isValid();
        return traced ? Optional.of(context) : Optional.empty();
    }

    // ---- background tasks ----------------------------------------------------------------------------------------

    /** The work of a background task. */
    @FunctionalInterface
    public interface Task<X extends Exception> {
        void run() throws X;
    }

    /**
     * {@code traceway.RunTask}: runs one tick of a background worker as a task. What it throws is recorded on the task
     * and thrown on; reporting it again further up is ignored.
     */
    public static <X extends Exception> void runTask(String name, Task<X> work) throws X {
        Telemetry t = current;
        if (t == null) {
            work.run();
            return;
        }
        AtomicBoolean idle = new AtomicBoolean();
        Span span = t.tracer().spanBuilder(name).setNoParent().setSpanKind(SpanKind.CONSUMER).startSpan();
        try (Scope _ = Context.root().with(span).with(IDLE_TASK, idle).makeCurrent()) {
            work.run();
            if (idle.get()) {
                span.setAttribute(TaskFilter.IDLE, true);
            }
        } catch (Throwable e) {
            record(span, e);
            throw e;
        } finally {
            span.end();
        }
    }

    /** {@code traceway.SkipTask}: this tick found nothing to do, so neither it nor its statements are reported. */
    public static void skipTask() {
        AtomicBoolean idle = Context.current().get(IDLE_TASK);
        if (idle != null) {
            idle.set(true);
        }
    }

    // ---- metrics -----------------------------------------------------------------------------------------------

    /** {@code traceway.CaptureMetric}: the last value per tag set within an export interval (5 s) is sent. */
    public static void metric(String name, double value) {
        metric(name, value, Map.of());
    }

    public static void metric(String name, double value, Map<String, String> tags) {
        Telemetry t = current;
        if (t != null) {
            t.gauge(name).set(value, attributes(tags), Context.root());
        }
    }

    /** {@code traceway.CaptureMetricMax}: the largest value per tag set within an export interval is sent. */
    public static void metricMax(String name, double value, Map<String, String> tags) {
        Telemetry t = current;
        if (t != null) {
            t.maxGauge(name).record(value, attributes(tags));
        }
    }

    /** {@code traceway.CaptureCount}: the sum of the events within an export interval is sent. */
    public static void count(String name, long n, Map<String, String> tags) {
        Telemetry t = current;
        if (t != null) {
            t.counter(name).add(n, attributes(tags), Context.root());
        }
    }

    private static Attributes attributes(Map<String, String> tags) {
        if (tags.isEmpty()) {
            return Attributes.empty();
        }
        AttributesBuilder attributes = Attributes.builder();
        tags.forEach(attributes::put);
        return attributes.build();
    }

    // ---- logs --------------------------------------------------------------------------------------------------

    /** Exports one log line, linked to the current request or task. {@code config.Log} calls this for every line. */
    public static void log(Severity severity, String message, Map<String, String> fields) {
        Telemetry t = current;
        if (t == null) {
            return;
        }
        Instant now = Instant.now();
        LogRecordBuilder log = t.logger().logRecordBuilder()
                .setContext(Context.current())
                .setTimestamp(now)
                .setObservedTimestamp(now)
                .setSeverity(severity)
                .setSeverityText(severity.name())
                .setBody(message);
        fields.forEach((key, value) -> log.setAttribute(AttributeKey.stringKey(key), value));
        log.emit();
    }
}
