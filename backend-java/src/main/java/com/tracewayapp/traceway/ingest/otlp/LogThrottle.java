package com.tracewayapp.traceway.ingest.otlp;

import com.tracewayapp.traceway.ingest.ClientLogLimiter;
import com.tracewayapp.traceway.ingest.ClientSide;
import com.tracewayapp.traceway.ingest.IngestMetrics;
import com.tracewayapp.traceway.projects.Project;
import com.tracewayapp.traceway.telemetry.model.ExceptionStackTrace;
import io.opentelemetry.proto.collector.logs.v1.ExportLogsServiceRequest;
import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.proto.logs.v1.LogRecord;
import io.opentelemetry.proto.logs.v1.ResourceLogs;
import io.opentelemetry.proto.logs.v1.ScopeLogs;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Applies the client log limit to an export.
 *
 * <p>Lifecycle and exception events share the log transport. They are admitted from an allowance of their own, so ordinary
 * logs cannot use their room up, and lifecycle events come before exceptions when a batch exceeds it.
 */
final class LogThrottle {
    private static final int LIFECYCLE = 0;
    private static final int EXCEPTION = 1;
    private static final int ORDINARY = 2;

    /** The export without the records over the limit; {@code review} is the issue to file about them, or null. */
    record Result(ExportLogsServiceRequest request, int dropped, ExceptionStackTrace review) {}

    private final ClientLogLimiter limiter;
    private final Project project;
    private final String clientIp;
    private final int dropped;
    private final int[] budgets;
    private boolean reviewDue;
    private ExceptionStackTrace review;

    private LogThrottle(ClientLogLimiter limiter, Project project, String clientIp, int dropped, int[] budgets, boolean reviewDue) {
        this.limiter = limiter;
        this.project = project;
        this.clientIp = clientIp;
        this.dropped = dropped;
        this.budgets = budgets;
        this.reviewDue = reviewDue;
    }

    static Result apply(IngestMetrics ingestMetrics, ClientLogLimiter limiter, Project project, String clientIp,
            ExportLogsServiceRequest request, Instant now) {
        ingestMetrics.logsReceived(request.getResourceLogsList().stream()
                .flatMap(resource -> resource.getScopeLogsList().stream()).mapToInt(ScopeLogs::getLogRecordsCount).sum());
        if (!ClientSide.is(project)) {
            return new Result(request, 0, null);
        }
        int[] counts = new int[3];
        for (ResourceLogs resource : request.getResourceLogsList()) {
            for (ScopeLogs scope : resource.getScopeLogsList()) {
                scope.getLogRecordsList().forEach(record -> counts[priority(record)]++);
            }
        }
        ClientLogLimiter.Admission admission =
                limiter.admit(project.id(), clientIp, counts[ORDINARY], counts[LIFECYCLE] + counts[EXCEPTION], now);
        int dropped = counts[LIFECYCLE] + counts[EXCEPTION] + counts[ORDINARY] - admission.ordinary() - admission.priority();
        ingestMetrics.logsDropped(dropped, admission.saturated());
        if (dropped == 0) {
            return new Result(request, 0, null);
        }
        int lifecycle = Math.min(admission.priority(), counts[LIFECYCLE]);
        LogThrottle throttle = new LogThrottle(limiter, project, clientIp, dropped,
                new int[] {lifecycle, admission.priority() - lifecycle, admission.ordinary()}, admission.flagged());
        ExportLogsServiceRequest.Builder kept = request.toBuilder();
        kept.getResourceLogsBuilderList().forEach(throttle::trim);
        return new Result(kept.build(), dropped, throttle.review);
    }

    private void trim(ResourceLogs.Builder resource) {
        List<KeyValue> resourceAttributes = resource.getResource().getAttributesList();
        for (ScopeLogs.Builder scope : resource.getScopeLogsBuilderList()) {
            List<LogRecord> kept = scope.getLogRecordsList().stream().filter(record -> keeps(record, resourceAttributes)).toList();
            scope.clearLogRecords().addAllLogRecords(kept);
        }
    }

    private boolean keeps(LogRecord record, List<KeyValue> resource) {
        int priority = priority(record);
        if (budgets[priority] > 0) {
            budgets[priority]--;
            return true;
        }
        if (reviewDue) {
            reviewDue = false;
            Map<String, String> attributes = new HashMap<>();
            putScalars(attributes, resource);
            putScalars(attributes, record.getAttributesList());
            review = limiter.review(project.id(), clientIp, dropped,
                    ExceptionAttributes.sessionId(record.getAttributesList(), resource), attributes);
        }
        return false;
    }

    private static void putScalars(Map<String, String> target, List<KeyValue> attributes) {
        Map<String, String> scalars = Attributes.scalars(attributes);
        if (scalars != null) {
            target.putAll(scalars);
        }
    }

    private static int priority(LogRecord record) {
        String event = Events.nameOf(record);
        return Events.isSessionEvent(event) ? LIFECYCLE : event.equals(Events.EXCEPTION) ? EXCEPTION : ORDINARY;
    }
}
