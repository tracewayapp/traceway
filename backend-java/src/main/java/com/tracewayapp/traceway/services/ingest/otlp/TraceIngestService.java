package com.tracewayapp.traceway.services.ingest.otlp;

import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.models.telemetry.AiTrace;
import com.tracewayapp.traceway.models.telemetry.ExceptionStackTrace;
import com.tracewayapp.traceway.repositories.telemetry.EndpointRows;
import com.tracewayapp.traceway.repositories.telemetry.SpanRows;
import com.tracewayapp.traceway.repositories.telemetry.SpanWrite;
import com.tracewayapp.traceway.services.ingest.ClientSide;
import com.tracewayapp.traceway.services.ingest.Healthchecks;
import com.tracewayapp.traceway.services.ingest.Healthchecks.SpanKey;
import com.tracewayapp.traceway.services.ingest.IngestMetrics;
import com.tracewayapp.traceway.services.ingest.IngestPermission;
import com.tracewayapp.traceway.services.ingest.IngestPermissions;
import com.tracewayapp.traceway.services.ingest.ReportEvent;
import com.tracewayapp.traceway.services.ingest.ReportListeners;
import com.tracewayapp.traceway.services.ingest.Stopwatch;
import com.tracewayapp.traceway.symbolicator.Symbolicator;
import io.opentelemetry.proto.collector.trace.v1.ExportTracePartialSuccess;
import io.opentelemetry.proto.collector.trace.v1.ExportTraceServiceRequest;
import io.opentelemetry.proto.collector.trace.v1.ExportTraceServiceResponse;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Service;

/** Takes in the spans of OpenTelemetry SDKs, and the requests, tasks, exceptions and AI calls they stand for. */
@Service
public class TraceIngestService {
    private final IngestPermissions ingestPermissions;
    private final IngestMetrics ingestMetrics;
    private final TraceWriter traceWriter;
    private final ReportListeners reportListeners;
    private final Symbolicator symbolicator;

    TraceIngestService(IngestPermissions ingestPermissions, IngestMetrics ingestMetrics, TraceWriter traceWriter,
            ReportListeners reportListeners, Symbolicator symbolicator) {
        this.ingestPermissions = ingestPermissions;
        this.ingestMetrics = ingestMetrics;
        this.traceWriter = traceWriter;
        this.reportListeners = reportListeners;
        this.symbolicator = symbolicator;
    }

    public ExportTraceServiceResponse store(Project project, Export<ExportTraceServiceRequest> export)
            throws InterruptedException {
        IngestPermission permission = ingestPermissions.of(project);
        if (!ClientSide.is(project) && permission.data() && export.protobuf() != null
                && storePlain(project, permission, export.protobuf())) {
            return ExportTraceServiceResponse.getDefaultInstance();
        }
        return store(project, permission, export.batch(), export.bytes());
    }

    /** False, with nothing stored, when the spans are more than rows or the store takes rows only as objects. */
    private boolean storePlain(Project project, IngestPermission permission, byte[] export) throws InterruptedException {
        Stopwatch stopwatch = new Stopwatch();
        try (SpanRows spans = traceWriter.newSpans(project); EndpointRows endpoints = traceWriter.newEndpoints(project)) {
            PlainSpans.Result plain =
                    spans == null || endpoints == null ? null : PlainSpans.read(project, export, spans, endpoints);
            if (plain == null) {
                return false;
            }
            if (plain.healthchecks() > 0) {
                ingestMetrics.healthchecksDropped(IngestMetrics.Signal.TRACES, plain.healthchecks());
            }
            ingestMetrics.reportPlan(project, permission);
            double convertMillis = stopwatch.lapMillis();
            traceWriter.store(spans, endpoints, plain.tasks());
            ingestMetrics.stored(new IngestMetrics.Batch(IngestMetrics.Signal.TRACES, "traces", convertMillis,
                    stopwatch.lapMillis(), spans.count() + endpoints.count() + plain.tasks().size(), export.length));
            tellListeners(project, permission, List.of(), List.of(), endpoints.count(), plain.tasks().size(), export.length);
            return true;
        }
    }

    private ExportTraceServiceResponse store(Project project, IngestPermission permission, ExportTraceServiceRequest export,
            int bytes) throws InterruptedException {
        Stopwatch stopwatch = new Stopwatch();
        ConvertedTraces converted =
                withoutHealthchecks(project, TraceConverter.convert(symbolicator, project, export)).permitted(permission);
        ingestMetrics.reportPlan(project, permission);
        double convertMillis = stopwatch.lapMillis();
        TraceWriter.Stored stored = traceWriter.store(project, converted);
        ingestMetrics.stored(new IngestMetrics.Batch(IngestMetrics.Signal.TRACES, "traces", convertMillis,
                stopwatch.lapMillis(), stored.rows().count(), bytes));
        ConvertedTraces rows = stored.rows();
        tellListeners(project, permission, rows.aiTraces(), rows.exceptions(), rows.endpoints().size(), rows.tasks().size(),
                bytes);
        return response(converted.invalidSpans(), stored.notStored());
    }

    private ConvertedTraces withoutHealthchecks(Project project, ConvertedTraces converted) {
        Healthchecks.Filtered filtered = Healthchecks.filter(project, converted.endpoints(), converted.exceptions());
        if (filtered.dropped().isEmpty()) {
            return converted;
        }
        Set<SpanKey> retained = new HashSet<>();
        filtered.endpoints().forEach(row -> retained.add(new SpanKey(row.traceId(), row.spanId())));
        converted.tasks().forEach(row -> retained.add(new SpanKey(row.traceId(), row.spanId())));
        converted.aiTraces().forEach(row -> retained.add(new SpanKey(row.traceId(), row.spanId())));
        List<SpanWrite> spans = Healthchecks.dropSubtrees(converted.spans(), filtered.dropped(), retained);
        ingestMetrics.healthchecksDropped(IngestMetrics.Signal.TRACES, filtered.dropped().size());
        return converted.withRequests(spans, filtered.endpoints());
    }

    private void tellListeners(Project project, IngestPermission permission, List<AiTrace> aiTraces,
            List<ExceptionStackTrace> exceptions, int endpoints, int tasks, int bytes) {
        if (project.organizationId() == null) {
            return;
        }
        ReportEvent event = ReportEvent.of(project.organizationId(), project.id())
                .withAiTraces(aiTraces).withExceptions(exceptions);
        reportListeners.stored(permission.data() ? event.withData(endpoints, tasks, bytes) : event);
    }

    private static ExportTraceServiceResponse response(long invalid, int notStored) {
        List<String> reasons = new ArrayList<>();
        if (invalid > 0) {
            reasons.add(invalid + " spans need valid non-zero trace and span IDs");
        }
        if (notStored > 0) {
            reasons.add(notStored + " spans could not be stored");
        }
        if (reasons.isEmpty()) {
            return ExportTraceServiceResponse.getDefaultInstance();
        }
        return ExportTraceServiceResponse.newBuilder().setPartialSuccess(ExportTracePartialSuccess.newBuilder()
                .setRejectedSpans(invalid + notStored).setErrorMessage(String.join("; ", reasons))).build();
    }
}
