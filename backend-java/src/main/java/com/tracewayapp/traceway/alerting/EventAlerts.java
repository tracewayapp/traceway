package com.tracewayapp.traceway.alerting;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The event-driven alert rules (new error, regression, AI trace cost, conversation cost, flagged content). Ingest calls
 * {@link #onReport} after a batch is stored; it returns at once and evaluates on a thread of its own.
 */
@Singleton
public final class EventAlerts {
    private final EventEvaluator eventEvaluator;

    @Inject
    EventAlerts(EventEvaluator eventEvaluator) {
        this.eventEvaluator = eventEvaluator;
    }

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

    /** Evaluates the project's event rules in the background; a batch without errors or AI calls is ignored. */
    public void onReport(Report event) {
        if (event.exceptionHashes().isEmpty() && event.aiTraces().isEmpty()) {
            return;
        }
        Thread.ofVirtual().name("event-alerts").start(() -> eventEvaluator.evaluate(event));
    }
}
