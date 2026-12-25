package com.tracewayapp.traceway.services.ingest;

import com.tracewayapp.traceway.models.notifications.ReportedAiTrace;
import com.tracewayapp.traceway.models.notifications.ReportedException;
import com.tracewayapp.traceway.services.notifications.EventAlerts;
import org.springframework.stereotype.Component;

/** Hands what an upload stored to the alert rules that react to single events. */
@Component
class EventAlertsBridge implements ReportListener {
    private final EventAlerts eventAlerts;

    EventAlertsBridge(EventAlerts eventAlerts) {
        this.eventAlerts = eventAlerts;
    }

    @Override
    public void stored(ReportEvent event) {
        if (event.exceptions().isEmpty() && event.aiTraces().isEmpty()) {
            return;
        }
        eventAlerts.onReport(new EventAlerts.Report(event.projectId(), event.exceptionHashes(),
                event.exceptions().stream().map(row -> new ReportedException(row.id(), row.projectId(), row.traceId(),
                        row.spanId(), row.exceptionHash(), row.stackTrace(), row.recordedAt(), row.attributes(), row.appVersion(),
                        row.serverName())).toList(),
                event.aiTraces().stream().map(call -> new ReportedAiTrace(call.traceName(), call.totalCost(),
                        call.conversationId(), call.userId(), call.flagged(), call.flaggedTerms())).toList()));
    }
}
