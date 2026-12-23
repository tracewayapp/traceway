package com.tracewayapp.traceway.alerting;

import com.tracewayapp.traceway.ingest.ReportEvent;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The event-driven alert rules (new error, regression, AI trace cost, conversation cost, flagged content). Ingest calls
 * {@link #onReport} after a batch is stored; it returns at once and evaluates on a thread of its own.
 */
public final class EventAlerts {
    private EventAlerts() {}

    /**
     * What a stored batch means to the rules ({@code hooks.ReportEvent}).
     *
     * @param exceptionHashes one entry per stored occurrence, repeats included
     * @param exceptions      the stored rows behind the hashes: rules describe an exception from them, because a read
     *                        right after the insert is not guaranteed to find the rows
     */
    public record Report(UUID projectId, List<String> exceptionHashes, List<ReportedException> exceptions,
                         List<ReportedAiTrace> aiTraces) {
        public Report {
            exceptionHashes = exceptionHashes == null ? List.of() : exceptionHashes;
            exceptions = exceptions == null ? List.of() : exceptions;
            aiTraces = aiTraces == null ? List.of() : aiTraces;
        }
    }

    /** The columns of an {@code exceptions_v2} row an alert describes it with. Ids are the stored hex forms. */
    public record ReportedException(UUID id, UUID projectId, String traceId, String spanId, String exceptionHash,
                                    String stackTrace, Instant recordedAt, Map<String, String> attributes,
                                    String appVersion, String serverName) {}

    /** {@code hooks.AiTraceInfo}. */
    public record ReportedAiTrace(String traceName, double totalCost, String conversationId, String userId,
                                  boolean flagged, List<String> flaggedTerms) {}

    /** Subscribed to {@code ReportHooks}: the alert's view of a stored upload. */
    static void onStored(ReportEvent event) {
        onReport(new Report(event.projectId(), event.exceptionHashes(), event.exceptions().stream()
                .map(e -> new ReportedException(e.id(), e.projectId(), e.traceId(), e.spanId(), e.exceptionHash(), e.stackTrace(),
                        e.recordedAt(), e.attributes(), e.appVersion(), e.serverName())).toList(),
                event.aiTraces().stream().map(t -> new ReportedAiTrace(t.traceName(), t.totalCost(), t.conversationId(), t.userId(),
                        t.flagged(), t.flaggedTerms())).toList()));
    }

    /** Evaluates the project's event rules in the background; a batch without errors or AI calls is ignored. */
    public static void onReport(Report event) {
        if (event.exceptionHashes().isEmpty() && event.aiTraces().isEmpty()) {
            return;
        }
        Thread.ofVirtual().name("event-alerts").start(() -> EventEvaluator.evaluate(event));
    }
}
