package com.tracewayapp.traceway.services.notifications;

import com.tracewayapp.traceway.models.notifications.ReportedAiTrace;
import com.tracewayapp.traceway.models.notifications.ReportedException;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * The event-driven alert rules (new error, regression, AI trace cost, conversation cost, flagged content). Ingest calls
 * {@link #onReport} after a batch is stored; it returns at once and evaluates on a thread of its own.
 */
@Service
public class EventAlerts {
    private final EventEvaluator eventEvaluator;

    EventAlerts(EventEvaluator eventEvaluator) {
        this.eventEvaluator = eventEvaluator;
    }

    /**
     * What a stored batch means to the rules.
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

    /** Evaluates the project's event rules in the background; a batch without errors or AI calls is ignored. */
    public void onReport(Report event) {
        if (event.exceptionHashes().isEmpty() && event.aiTraces().isEmpty()) {
            return;
        }
        Thread.ofVirtual().name("event-alerts").start(() -> eventEvaluator.evaluate(event));
    }
}
