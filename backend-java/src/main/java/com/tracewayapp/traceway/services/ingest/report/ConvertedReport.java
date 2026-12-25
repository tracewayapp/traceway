package com.tracewayapp.traceway.services.ingest.report;

import com.tracewayapp.traceway.models.telemetry.Endpoint;
import com.tracewayapp.traceway.models.telemetry.ExceptionStackTrace;
import com.tracewayapp.traceway.models.telemetry.MetricPoint;
import com.tracewayapp.traceway.models.telemetry.SessionUpsert;
import com.tracewayapp.traceway.models.telemetry.Task;
import com.tracewayapp.traceway.repositories.telemetry.SpanWrite;
import com.tracewayapp.traceway.services.ingest.IngestPermission;
import com.tracewayapp.traceway.services.recordings.RecordingJob;
import java.util.ArrayList;
import java.util.List;

/** The rows of a native report. */
record ConvertedReport(
        List<SpanWrite> spans,
        List<Endpoint> endpoints,
        List<Task> tasks,
        List<SessionUpsert> sessions,
        List<ExceptionStackTrace> exceptions,
        List<MetricPoint> points,
        List<RecordingJob> recordings) {
    static ConvertedReport empty() {
        return new ConvertedReport(new ArrayList<>(), new ArrayList<>(), new ArrayList<>(), new ArrayList<>(), new ArrayList<>(),
                new ArrayList<>(), new ArrayList<>());
    }

    ConvertedReport withRequests(List<SpanWrite> keptSpans, List<Endpoint> keptEndpoints) {
        return new ConvertedReport(keptSpans, keptEndpoints, tasks, sessions, exceptions, points, recordings);
    }

    /** Sessions are not limited by the plan. */
    ConvertedReport permitted(IngestPermission permission) {
        boolean data = permission.data();
        return new ConvertedReport(data ? spans : List.of(), data ? endpoints : List.of(), data ? tasks : List.of(), sessions,
                permission.exceptions() ? exceptions : List.of(), data ? points : List.of(),
                permission.replay() ? recordings : List.of());
    }

    int recordingBytes() {
        return recordings.stream().mapToInt(job -> job.body().length).sum();
    }

    int telemetryRows() {
        return spans.size() + endpoints.size() + tasks.size() + exceptions.size() + points.size();
    }
}
