package com.tracewayapp.traceway.ingest.report;

import com.tracewayapp.traceway.ingest.IngestPermission;
import com.tracewayapp.traceway.ingest.recordings.RecordingJob;
import com.tracewayapp.traceway.telemetry.model.Endpoint;
import com.tracewayapp.traceway.telemetry.model.ExceptionStackTrace;
import com.tracewayapp.traceway.telemetry.model.MetricPoint;
import com.tracewayapp.traceway.telemetry.model.SessionUpsert;
import com.tracewayapp.traceway.telemetry.model.Task;
import com.tracewayapp.traceway.telemetry.store.SpanWrite;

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
