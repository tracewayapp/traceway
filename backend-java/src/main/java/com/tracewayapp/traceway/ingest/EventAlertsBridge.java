package com.tracewayapp.traceway.ingest;

import com.tracewayapp.traceway.alerting.EventAlerts;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

/** Hands what an upload stored to the alert rules that react to single events. */
@Singleton
final class EventAlertsBridge {
    private final EventAlerts eventAlerts;

    @Inject
    EventAlertsBridge(EventAlerts eventAlerts) {
        this.eventAlerts = eventAlerts;
    }

    void onReport(ReportEvent event) {
        if (event.exceptions().isEmpty() && event.aiTraces().isEmpty()) {
            return;
        }
        eventAlerts.onReport(new EventAlerts.Report(event.projectId(), event.exceptionHashes(),
                event.exceptions().stream().map(row -> new EventAlerts.ReportedException(row.id(), row.projectId(), row.traceId(),
                        row.spanId(), row.exceptionHash(), row.stackTrace(), row.recordedAt(), row.attributes(), row.appVersion(),
                        row.serverName())).toList(),
                event.aiTraces().stream().map(call -> new EventAlerts.ReportedAiTrace(call.traceName(), call.totalCost(),
                        call.conversationId(), call.userId(), call.flagged(), call.flaggedTerms())).toList()));
    }
}
