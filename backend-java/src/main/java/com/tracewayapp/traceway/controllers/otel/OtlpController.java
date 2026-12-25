package com.tracewayapp.traceway.controllers.otel;

import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.security.CurrentProject;
import com.tracewayapp.traceway.security.IngestToken;
import com.tracewayapp.traceway.services.clientmetrics.Sender;
import com.tracewayapp.traceway.services.ingest.otlp.LogIngestService;
import com.tracewayapp.traceway.services.ingest.otlp.MetricIngestService;
import com.tracewayapp.traceway.services.ingest.otlp.TraceIngestService;
import com.tracewayapp.traceway.services.profiling.ProfileIngestService;
import com.tracewayapp.traceway.web.limits.Admission;
import com.tracewayapp.traceway.web.limits.Admission.Prefetch;
import com.tracewayapp.traceway.web.limits.Admission.Queue;
import com.tracewayapp.traceway.web.limits.MaxBody;
import com.tracewayapp.traceway.web.otlp.OtlpUpload;
import io.opentelemetry.proto.collector.logs.v1.ExportLogsServiceRequest;
import io.opentelemetry.proto.collector.metrics.v1.ExportMetricsServiceRequest;
import io.opentelemetry.proto.collector.profiles.v1development.ExportProfilesServiceRequest;
import io.opentelemetry.proto.collector.trace.v1.ExportTraceServiceRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** OTLP over HTTP: what OpenTelemetry SDKs, collectors and the Traceway SDKs from 2.0 on export. */
@RestController
@RequestMapping("/api/otel")
@IngestToken
@MaxBody(MaxBody.OWN)
class OtlpController {
    private final TraceIngestService traceIngestService;
    private final MetricIngestService metricIngestService;
    private final LogIngestService logIngestService;
    private final ProfileIngestService profileIngestService;

    OtlpController(TraceIngestService traceIngestService, MetricIngestService metricIngestService,
            LogIngestService logIngestService, ProfileIngestService profileIngestService) {
        this.traceIngestService = traceIngestService;
        this.metricIngestService = metricIngestService;
        this.logIngestService = logIngestService;
        this.profileIngestService = profileIngestService;
    }

    @PostMapping("/v1/traces")
    @Admission(value = Queue.TELEMETRY, prefetch = Prefetch.OTLP)
    ResponseEntity<byte[]> traces(@CurrentProject Project project, OtlpUpload<ExportTraceServiceRequest> upload)
            throws InterruptedException {
        return upload.answer(traceIngestService.store(project, upload.batch(), upload.bytes()));
    }

    @PostMapping("/v1/metrics")
    @Admission(value = Queue.METRICS, prefetch = Prefetch.OTLP)
    ResponseEntity<byte[]> metrics(@CurrentProject Project project, Sender sender,
            OtlpUpload<ExportMetricsServiceRequest> upload) {
        return upload.answer(metricIngestService.store(project, sender, upload.batch(), upload.bytes()));
    }

    @PostMapping("/v1/logs")
    @Admission(value = Queue.TELEMETRY, prefetch = Prefetch.OTLP)
    ResponseEntity<byte[]> logs(@CurrentProject Project project, Sender sender, OtlpUpload<ExportLogsServiceRequest> upload) {
        return upload.answer(logIngestService.store(project, sender, upload.batch(), upload.bytes()));
    }

    @PostMapping("/v1development/profiles")
    @Admission(value = Queue.TELEMETRY, prefetch = Prefetch.OTLP)
    ResponseEntity<byte[]> profiles(@CurrentProject Project project, OtlpUpload<ExportProfilesServiceRequest> upload) {
        return upload.answer(profileIngestService.store(project, upload.batch(), upload.bytes()));
    }
}
