package com.tracewayapp.traceway.services.ingest;

import com.tracewayapp.traceway.models.telemetry.AiTrace;
import com.tracewayapp.traceway.models.telemetry.ExceptionStackTrace;
import java.util.List;
import java.util.UUID;

/**
 * What one stored upload held, for alert rules and usage counting.
 *
 * @param exceptions the stored rows: a read right after the insert is not guaranteed to find them
 */
public record ReportEvent(
        int organizationId,
        UUID projectId,
        int endpointCount,
        int errorCount,
        int taskCount,
        int recordingCount,
        int telemetryBytes,
        int recordingBytes,
        List<ExceptionStackTrace> exceptions,
        List<AiTrace> aiTraces) {
    /** An event for a permitted upload; the counters of what it held are added with the {@code with} methods. */
    public static ReportEvent of(int organizationId, UUID projectId) {
        return new ReportEvent(organizationId, projectId, 0, 0, 0, 0, 0, 0, List.of(), List.of());
    }

    public ReportEvent withData(int endpoints, int tasks, int bytes) {
        return new ReportEvent(organizationId, projectId, endpoints, errorCount, tasks, recordingCount, bytes, recordingBytes,
                exceptions, aiTraces);
    }

    public ReportEvent withExceptions(List<ExceptionStackTrace> stored) {
        return new ReportEvent(organizationId, projectId, endpointCount, stored.size(), taskCount, recordingCount, telemetryBytes,
                recordingBytes, stored, aiTraces);
    }

    public ReportEvent withAiTraces(List<AiTrace> stored) {
        return new ReportEvent(organizationId, projectId, endpointCount, errorCount, taskCount, recordingCount, telemetryBytes,
                recordingBytes, exceptions, stored);
    }

    public ReportEvent withRecordings(int recordings, int bytes) {
        return new ReportEvent(organizationId, projectId, endpointCount, errorCount, taskCount, recordings, telemetryBytes, bytes,
                exceptions, aiTraces);
    }

    /** One hash per stored occurrence, repeats included. */
    public List<String> exceptionHashes() {
        return exceptions.stream().map(ExceptionStackTrace::exceptionHash).toList();
    }
}
