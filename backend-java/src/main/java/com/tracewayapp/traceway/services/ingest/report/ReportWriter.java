package com.tracewayapp.traceway.services.ingest.report;

import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.models.telemetry.MetricPoint;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.monitoring.TracedSpan;
import com.tracewayapp.traceway.repositories.telemetry.EndpointRepository;
import com.tracewayapp.traceway.repositories.telemetry.ExceptionRepository;
import com.tracewayapp.traceway.repositories.telemetry.MetricPointRepository;
import com.tracewayapp.traceway.repositories.telemetry.SessionRepository;
import com.tracewayapp.traceway.repositories.telemetry.SpanRepository;
import com.tracewayapp.traceway.repositories.telemetry.TaskRepository;
import com.tracewayapp.traceway.services.metrics.MetricRegistrar;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

/** Stores the rows of a native report. */
@Service
class ReportWriter {
    private final SpanRepository spanRepository;
    private final EndpointRepository endpointRepository;
    private final TaskRepository taskRepository;
    private final SessionRepository sessionRepository;
    private final ExceptionRepository exceptionRepository;
    private final MetricPointRepository metricPointRepository;
    private final MetricRegistrar metricRegistrar;

    ReportWriter(SpanRepository spanRepository, EndpointRepository endpointRepository, TaskRepository taskRepository,
            SessionRepository sessionRepository, ExceptionRepository exceptionRepository,
            MetricPointRepository metricPointRepository, MetricRegistrar metricRegistrar) {
        this.spanRepository = spanRepository;
        this.endpointRepository = endpointRepository;
        this.taskRepository = taskRepository;
        this.sessionRepository = sessionRepository;
        this.exceptionRepository = exceptionRepository;
        this.metricPointRepository = metricPointRepository;
        this.metricRegistrar = metricRegistrar;
    }

    /** A failure answers 500, on which the SDKs send the batch again. */
    void store(Project project, ConvertedReport rows) {
        traced("report.insert.spans", () -> spanRepository.insertNative(rows.spans()));
        if (!rows.endpoints().isEmpty()) {
            traced("report.insert.endpoints", () -> endpointRepository.insert(rows.endpoints()));
        }
        if (!rows.tasks().isEmpty()) {
            traced("report.insert.tasks", () -> taskRepository.insert(rows.tasks()));
        }
        if (!rows.sessions().isEmpty()) {
            traced("report.upsert.sessions", () -> sessionRepository.upsert(rows.sessions()));
        }
        traced("report.insert.exceptions", () -> exceptionRepository.insert(rows.exceptions()));
        if (!rows.points().isEmpty()) {
            traced("report.insert.metric_points", () -> metricPointRepository.insert(rows.points()));
            metricRegistrar.registerNames(project.id(),
                    rows.points().stream().map(MetricPoint::name).collect(Collectors.toSet()));
        }
    }

    private static void traced(String span, Runnable insert) {
        try (TracedSpan _ = Monitoring.startSpan(span)) {
            insert.run();
        }
    }
}
