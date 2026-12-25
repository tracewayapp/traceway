package com.tracewayapp.traceway.services.ingest.otlp;

import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.models.telemetry.ExceptionStackTrace;
import com.tracewayapp.traceway.services.ingest.ClientLogLimiter;
import com.tracewayapp.traceway.services.ingest.ClientSide;
import com.tracewayapp.traceway.services.ingest.IngestMetrics;
import io.opentelemetry.proto.collector.logs.v1.ExportLogsServiceRequest;
import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.proto.logs.v1.LogRecord;
import io.opentelemetry.proto.logs.v1.ResourceLogs;
import io.opentelemetry.proto.logs.v1.ScopeLogs;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;

/**
 * Applies the client log limit to an export.
 *
 * <p>Lifecycle and exception events share the log transport. They are admitted from an allowance of their own, so ordinary
 * logs cannot use their room up, and lifecycle events come before exceptions when a batch exceeds it.
 */
@Service
class LogThrottle {
    private static final int LIFECYCLE = 0;
    private static final int EXCEPTION = 1;
    private static final int ORDINARY = 2;

    private final ClientLogLimiter limiter;
    private final IngestMetrics ingestMetrics;

    LogThrottle(ClientLogLimiter limiter, IngestMetrics ingestMetrics) {
        this.limiter = limiter;
        this.ingestMetrics = ingestMetrics;
    }

    /**
     * The export without the records over the limit.
     *
     * @param review the issue to file about them, or null
     */
    record Result(ExportLogsServiceRequest export, int dropped, @Nullable ExceptionStackTrace review) {}

    Result apply(Project project, String clientIp, ExportLogsServiceRequest export, Instant now) {
        ingestMetrics.logsReceived(export.getResourceLogsList().stream()
                .flatMap(resource -> resource.getScopeLogsList().stream()).mapToInt(ScopeLogs::getLogRecordsCount).sum());
        if (!ClientSide.is(project)) {
            return new Result(export, 0, null);
        }
        int[] counts = new int[3];
        for (ResourceLogs resource : export.getResourceLogsList()) {
            for (ScopeLogs scope : resource.getScopeLogsList()) {
                scope.getLogRecordsList().forEach(record -> counts[priority(record)]++);
            }
        }
        ClientLogLimiter.Admission admission =
                limiter.admit(project.id(), clientIp, counts[ORDINARY], counts[LIFECYCLE] + counts[EXCEPTION], now);
        int dropped = counts[LIFECYCLE] + counts[EXCEPTION] + counts[ORDINARY] - admission.ordinary() - admission.priority();
        ingestMetrics.logsDropped(dropped, admission.saturated());
        if (dropped == 0) {
            return new Result(export, 0, null);
        }
        int lifecycle = Math.min(admission.priority(), counts[LIFECYCLE]);
        Trim trim = new Trim(new int[] {lifecycle, admission.priority() - lifecycle, admission.ordinary()});
        ExportLogsServiceRequest.Builder kept = export.toBuilder();
        kept.getResourceLogsBuilderList().forEach(trim::apply);
        ExceptionStackTrace review = !admission.flagged() || trim.firstLost == null ? null
                : limiter.review(project.id(), clientIp, dropped, trim.firstLost.sessionId(), trim.firstLost.attributes());
        return new Result(kept.build(), dropped, review);
    }

    private record Lost(UUID sessionId, Map<String, String> attributes) {
        static Lost of(LogRecord record, List<KeyValue> resource) {
            Map<String, String> attributes = new HashMap<>();
            putScalars(attributes, resource);
            putScalars(attributes, record.getAttributesList());
            return new Lost(ExceptionAttributes.sessionId(record.getAttributesList(), resource), attributes);
        }

        private static void putScalars(Map<String, String> target, List<KeyValue> attributes) {
            Map<String, String> scalars = Attributes.scalars(attributes);
            if (scalars != null) {
                target.putAll(scalars);
            }
        }
    }

    /** Takes the records out that exceed what is left for their priority. */
    private static final class Trim {
        private final int[] budgets;
        private Lost firstLost;

        Trim(int[] budgets) {
            this.budgets = budgets;
        }

        void apply(ResourceLogs.Builder resource) {
            List<KeyValue> attributes = resource.getResource().getAttributesList();
            for (ScopeLogs.Builder scope : resource.getScopeLogsBuilderList()) {
                List<LogRecord> kept = scope.getLogRecordsList().stream().filter(record -> keeps(record, attributes)).toList();
                scope.clearLogRecords().addAllLogRecords(kept);
            }
        }

        private boolean keeps(LogRecord record, List<KeyValue> resource) {
            int priority = priority(record);
            if (budgets[priority] > 0) {
                budgets[priority]--;
                return true;
            }
            if (firstLost == null) {
                firstLost = Lost.of(record, resource);
            }
            return false;
        }
    }

    private static int priority(LogRecord record) {
        String event = Events.nameOf(record);
        return Events.isSessionEvent(event) ? LIFECYCLE : event.equals(Events.EXCEPTION) ? EXCEPTION : ORDINARY;
    }
}
