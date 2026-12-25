package com.tracewayapp.traceway.monitoring;

import com.tracewayapp.traceway.config.Log;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.logs.Severity;
import io.opentelemetry.api.trace.SpanId;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.metrics.data.AggregationTemporality;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.trace.data.SpanData;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MonitoringTest {
    private Recorder recorder;

    @BeforeEach
    void start() {
        recorder = new Recorder();
    }

    @AfterEach
    void stop() throws Exception {
        recorder.close();
    }

    private static Attributes event(SpanData span) {
        assertEquals(1, span.getEvents().size());
        assertEquals("exception", span.getEvents().getFirst().getName());
        return span.getEvents().getFirst().getAttributes();
    }

    private static String text(Attributes attributes, String key) {
        return attributes.get(AttributeKey.stringKey(key));
    }

    @Test
    void capturedExceptionIsAnIssueOfItsOwn() throws Exception {
        Monitoring.runTask("tick", () -> Monitoring.captureException("reading a file", new IllegalStateException("gone")));

        SpanData issue = recorder.span("exception");
        assertEquals(SpanId.getInvalid(), issue.getParentSpanId());
        assertEquals(SpanKind.INTERNAL, issue.getKind());
        assertEquals(StatusCode.ERROR, issue.getStatus().getStatusCode());
        assertEquals("java.lang.IllegalStateException", text(event(issue), "exception.type"));
        assertEquals("reading a file: gone", text(event(issue), "exception.message"));
        assertTrue(text(event(issue), "exception.stacktrace").startsWith("java.lang.IllegalStateException: reading a file: gone\n\tat "));
        assertEquals(StatusCode.UNSET, recorder.span("tick").getStatus().getStatusCode());
    }

    @Test
    void captureOnSpanMarksTheTask() throws Exception {
        Monitoring.runTask("tick", () -> Monitoring.captureOnSpan(new IllegalStateException("gone")));

        assertEquals(List.of("tick"), recorder.spanNames());
        assertEquals("gone", recorder.span("tick").getStatus().getDescription());
    }

    @Test
    void failedTaskIsReportedOnce() {
        var failure = new IllegalStateException("boom");
        var thrown = assertThrows(IllegalStateException.class, () -> Monitoring.runTask("tick", () -> {
            Monitoring.skipTask();
            throw failure;
        }));
        Monitoring.captureException("worker", thrown);

        assertSame(failure, thrown);
        assertEquals(List.of("tick"), recorder.spanNames());
        assertEquals(StatusCode.ERROR, recorder.span("tick").getStatus().getStatusCode());
        assertEquals(SpanKind.CONSUMER, recorder.span("tick").getKind());
    }

    @Test
    void idleTaskIsDroppedWithItsSpans() throws Exception {
        Monitoring.runTask("idle", () -> {
            Monitoring.startSpan("SELECT jobs").close();
            Monitoring.skipTask();
        });
        Monitoring.runTask("busy", () -> Monitoring.startSpan("DELETE jobs").close());

        assertEquals(List.of("DELETE jobs", "busy"), recorder.spanNames());
    }

    @Test
    void busyTaskReleasesItsSpansEarly() throws Exception {
        Monitoring.runTask("busy", () -> {
            for (int i = 1; i < TaskFilter.HELD_SPAN_LIMIT; i++) {
                Monitoring.startSpan("work").close();
            }
            assertEquals(0, recorder.spans().size());
            Monitoring.startSpan("work").close();
            assertEquals(TaskFilter.HELD_SPAN_LIMIT, recorder.spans().size());
            Monitoring.startSpan("work").close();
            assertEquals(TaskFilter.HELD_SPAN_LIMIT + 1, recorder.spans().size());
        });
        assertEquals("busy", recorder.spanNames().getLast());
    }

    @Test
    void spansNestAndNeedAParent() throws Exception {
        Monitoring.startSpan("orphan").close();
        Monitoring.runTask("task", () -> {
            try (var span = Monitoring.startSpan("outer").set("rows", 3)) {
                Monitoring.startSpan("inner").close();
            }
        });

        assertEquals(List.of("inner", "outer", "task"), recorder.spanNames());
        assertEquals(recorder.span("outer").getSpanId(), recorder.span("inner").getParentSpanId());
        assertEquals(recorder.span("task").getSpanId(), recorder.span("outer").getParentSpanId());
        assertEquals("3", text(recorder.span("outer").getAttributes(), "rows"));
    }

    @Test
    void inheritedWorkKeepsItsParent() throws Exception {
        Monitoring.runTask("task", () -> Thread.ofVirtual().start(
                Monitoring.inherit(() -> Monitoring.startSpan("child").close())).join());

        assertEquals(recorder.span("task").getSpanId(), recorder.span("child").getParentSpanId());
    }

    @Test
    void statementsHonourTheOptOut() throws Exception {
        assertTrue(Monitoring.statementParent().isEmpty());
        Monitoring.runTask("task", () -> {
            assertTrue(Monitoring.statementParent().isPresent());
            try (Scope _ = Monitoring.withoutStatements()) {
                assertTrue(Monitoring.statementParent().isEmpty());
                try (var _ = Monitoring.startSpan("nested")) {
                    assertTrue(Monitoring.statementParent().isEmpty());
                }
            }
            assertTrue(Monitoring.statementParent().isPresent());
        });
    }

    @Test
    void messageIsFlaggedAsAMessage() {
        Monitoring.captureMessage("disk almost full");

        Attributes attributes = event(recorder.span("exception"));
        assertEquals("disk almost full", text(attributes, "exception.message"));
        assertEquals(true, attributes.get(AttributeKey.booleanKey("traceway.is_message")));
        assertEquals(2, attributes.size());
    }

    @Test
    void metricsAreDeltas() {
        Monitoring.count("rows", 2, Map.of("signal", "logs"));
        Monitoring.count("rows", 3, Map.of("signal", "logs"));
        Monitoring.metric("depth", 7);
        Monitoring.metric("depth", 4);
        Monitoring.metricMax("batch", 9, Map.of());
        Monitoring.metricMax("batch", 2, Map.of());

        MetricData rows = metric("rows");
        assertEquals(AggregationTemporality.DELTA, rows.getLongSumData().getAggregationTemporality());
        assertEquals(5, rows.getLongSumData().getPoints().iterator().next().getValue());
        Monitoring.count("rows", 1, Map.of("signal", "logs"));
        assertEquals(1, metric("rows").getLongSumData().getPoints().iterator().next().getValue());
    }

    @Test
    void gaugesKeepTheLastAndMaxGaugesTheLargestValue() {
        Monitoring.metric("depth", 7);
        Monitoring.metric("depth", 4);
        Monitoring.metricMax("batch", 9, Map.of());
        Monitoring.metricMax("batch", 2, Map.of());

        var all = recorder.metrics.collectAllMetrics();
        assertEquals(4, point(all, "depth"));
        assertEquals(9, point(all, "batch"));

        Monitoring.metricMax("batch", 1, Map.of());
        var next = recorder.metrics.collectAllMetrics();
        assertEquals(1, point(next, "batch"));
        assertFalse(next.stream().anyMatch(m -> m.getName().equals("depth")));
    }

    private MetricData metric(String name) {
        return recorder.metrics.collectAllMetrics().stream().filter(m -> m.getName().equals(name)).findFirst().orElseThrow();
    }

    private static double point(java.util.Collection<MetricData> all, String name) {
        return all.stream().filter(m -> m.getName().equals(name)).findFirst().orElseThrow()
                .getDoubleGaugeData().getPoints().iterator().next().getValue();
    }

    @Test
    void logLinesAreExportedExceptLocalOnes() throws Exception {
        Monitoring.runTask("task", () -> Log.warn("queue is %d%% full", 90));
        Log.failure("Failed to send");
        Log.local("token twp_secret");

        var logs = recorder.logs.getFinishedLogRecordItems();
        assertEquals(List.of("WARNING: queue is 90% full", "Failed to send"),
                logs.stream().map(l -> l.getBodyValue().asString()).toList());
        assertEquals(Severity.WARN, logs.getFirst().getSeverity());
        assertEquals(recorder.span("task").getSpanId(), logs.getFirst().getSpanContext().getSpanId());
        assertEquals(Severity.ERROR, logs.getLast().getSeverity());
    }

    @Test
    void stacksLeaveOutTheWrappers() throws Exception {
        AtomicReference<String> direct = new AtomicReference<>();
        Runnable work = () -> direct.set(StackTraces.format(new IllegalStateException("x", new RuntimeException("first\nsecond"))));
        Monitoring.runTask("task", work::run);

        assertFalse(direct.get().contains("Monitoring.runTask"), direct.get());
        assertFalse(direct.get().contains("second"), direct.get());
        assertTrue(direct.get().contains("Caused by: java.lang.RuntimeException: first\n"), direct.get());
        assertFalse(direct.get().matches("(?s).*lambda\\$\\w+\\$\\d+.*"), direct.get());
    }

    @Test
    void resourceSurvivesMalformedAttributes() {
        var resource = Telemetry.resource(Map.of(
                "OTEL_RESOURCE_ATTRIBUTES", "broken,=x,deployment.environment=a%20b,service.name=from-attributes"));
        assertEquals("a b", resource.getAttribute(AttributeKey.stringKey("deployment.environment")));
        assertEquals("from-attributes", resource.getAttribute(AttributeKey.stringKey("service.name")));
        assertEquals("named", Telemetry.resource(Map.of("OTEL_SERVICE_NAME", "named",
                "OTEL_RESOURCE_ATTRIBUTES", "service.name=x")).getAttribute(AttributeKey.stringKey("service.name")));
    }

    @Test
    void nothingHappensWhenOff() throws Exception {
        recorder.close();
        AtomicReference<String> ran = new AtomicReference<>();
        Monitoring.runTask("task", () -> {
            Monitoring.skipTask();
            Monitoring.startSpan("s").set("k", 1).close();
            ran.set("yes");
        });
        Monitoring.captureException(new RuntimeException("x"));
        Monitoring.metric("m", 1);
        assertEquals("yes", ran.get());
        assertTrue(recorder.spans().isEmpty());
    }
}
