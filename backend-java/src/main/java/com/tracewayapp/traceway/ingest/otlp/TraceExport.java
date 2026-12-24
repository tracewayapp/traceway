package com.tracewayapp.traceway.ingest.otlp;

import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.Handler;
import com.tracewayapp.traceway.ingest.CaptureProgress;
import com.tracewayapp.traceway.ingest.Healthchecks.SpanKey;
import com.tracewayapp.traceway.ingest.Healthchecks;
import com.tracewayapp.traceway.ingest.IngestMetrics;
import com.tracewayapp.traceway.ingest.IngestMiddleware;
import com.tracewayapp.traceway.ingest.IngestPermission;
import com.tracewayapp.traceway.ingest.IngestPermissions;
import com.tracewayapp.traceway.ingest.ReportEvent;
import com.tracewayapp.traceway.ingest.ReportHooks;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.projects.Project;
import com.tracewayapp.traceway.storage.ObjectStore;
import com.tracewayapp.traceway.symbolication.Symbolicator;
import com.tracewayapp.traceway.telemetry.model.AiTrace;
import com.tracewayapp.traceway.telemetry.model.Endpoint;
import com.tracewayapp.traceway.telemetry.model.ExceptionStackTrace;
import com.tracewayapp.traceway.telemetry.model.Task;
import com.tracewayapp.traceway.telemetry.store.AiTraceRepository;
import com.tracewayapp.traceway.telemetry.store.EndpointRepository;
import com.tracewayapp.traceway.telemetry.store.ExceptionRepository;
import com.tracewayapp.traceway.telemetry.store.SpanInsert;
import com.tracewayapp.traceway.telemetry.store.SpanOwner;
import com.tracewayapp.traceway.telemetry.store.SpanRepository;
import com.tracewayapp.traceway.telemetry.store.SpanWrite;
import com.tracewayapp.traceway.telemetry.store.TaskRepository;
import io.opentelemetry.proto.collector.trace.v1.ExportTracePartialSuccess;
import io.opentelemetry.proto.collector.trace.v1.ExportTraceServiceRequest;
import io.opentelemetry.proto.collector.trace.v1.ExportTraceServiceResponse;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/** {@code POST /api/otel/v1/traces}. */
@Singleton
public final class TraceExport implements Handler {
    private final IngestPermissions ingestPermissions;
    private final IngestMetrics ingestMetrics;
    private final SpanRepository spanRepository;
    private final EndpointRepository endpointRepository;
    private final TaskRepository taskRepository;
    private final ExceptionRepository exceptionRepository;
    private final AiTraceRepository aiTraceRepository;
    private final CaptureProgress captureProgress;
    private final ObjectStore objectStore;
    private final ReportHooks reportHooks;
    private final Symbolicator symbolicator;

    @Inject
    TraceExport(IngestPermissions ingestPermissions, IngestMetrics ingestMetrics, SpanRepository spanRepository,
            EndpointRepository endpointRepository, TaskRepository taskRepository, ExceptionRepository exceptionRepository,
            AiTraceRepository aiTraceRepository, CaptureProgress captureProgress, ObjectStore objectStore,
            ReportHooks reportHooks, Symbolicator symbolicator) {
        this.ingestPermissions = ingestPermissions;
        this.ingestMetrics = ingestMetrics;
        this.spanRepository = spanRepository;
        this.endpointRepository = endpointRepository;
        this.taskRepository = taskRepository;
        this.exceptionRepository = exceptionRepository;
        this.aiTraceRepository = aiTraceRepository;
        this.captureProgress = captureProgress;
        this.objectStore = objectStore;
        this.reportHooks = reportHooks;
        this.symbolicator = symbolicator;
    }

    /** The rows to store, after the healthchecks, the plan and the refused spans took theirs out. */
    private record Rows(List<SpanWrite> spans, List<Endpoint> endpoints, List<Task> tasks, List<ExceptionStackTrace> exceptions,
            List<AiTrace> aiTraces, List<AiSpan.Conversation> conversations) {
        /** The rows whose source span passes. */
        Rows projectedFrom(Predicate<SpanKey> kept) {
            List<AiTrace> calls = filter(aiTraces, row -> kept.test(new SpanKey(row.traceId(), row.spanId())));
            Set<String> stored = calls.stream().map(AiTrace::storageKey).collect(Collectors.toSet());
            return new Rows(spans, filter(endpoints, row -> kept.test(new SpanKey(row.traceId(), row.spanId()))),
                    filter(tasks, row -> kept.test(new SpanKey(row.traceId(), row.spanId()))),
                    filter(exceptions, row -> kept.test(new SpanKey(row.traceId(), row.spanId()))), calls,
                    filter(conversations, conversation -> stored.contains(conversation.storageKey())));
        }

        private static <T> List<T> filter(List<T> rows, Predicate<T> kept) {
            return rows.stream().filter(kept).toList();
        }

        int count() {
            return spans.size() + endpoints.size() + tasks.size() + exceptions.size() + aiTraces.size();
        }
    }

    private record Write(String stage, Future<?> result) {
        /** Runs {@code insert} on its own thread and notes on the request span when it was done. */
        static Write start(ExecutorService tables, long begun, String stage, Runnable insert) {
            return new Write(stage, tables.submit(Monitoring.inherit(() -> {
                insert.run();
                Monitoring.setAttribute("ingest.traces." + stage.replace(' ', '_') + ".store_ms",
                        String.format(Locale.ROOT, "%.1f", (System.nanoTime() - begun) / 1e6));
            })));
        }

        /** Null when it went through. */
        Throwable failure() throws InterruptedException {
            try {
                result.get();
                return null;
            } catch (ExecutionException e) {
                return e.getCause();
            }
        }
    }

    @Override
    public void handle(Ctx c) throws Exception {
        Project project = AuthContext.project(c);
        IngestPermission permission = ingestPermissions.of(project);
        OtlpHttp.Decoded<ExportTraceServiceRequest> export;
        try {
            export = OtlpHttp.decode(c, IngestMiddleware.MAX_OTLP_BYTES, ExportTraceServiceRequest.getDefaultInstance(), true);
        } catch (IOException e) {
            OtlpHttp.reject(c, e);
            return;
        }
        Storing timer = new Storing();
        ConvertedTraces converted = TraceConverter.convert(symbolicator, project, export.request());
        Rows rows = permitted(withoutHealthchecks(project, converted), permission);
        ingestMetrics.reportPlan(project, permission);
        double convertMillis = timer.lapMillis();

        SpanInsert insert = spanRepository.prepareInsert(rows.spans());
        if (!insert.rejected().isEmpty()) {
            Set<SpanKey> refused = keys(insert.rejected());
            rows = rows.projectedFrom(source -> !refused.contains(source));
        }
        List<SpanOwner> notStored = new ArrayList<>(insert.rejected());
        Write failed = store(project, rows, insert, notStored);
        if (failed != null) {
            Storing.abort(c, failed.stage(), failed.failure());
            return;
        }
        ingestMetrics.stored(new IngestMetrics.Batch(IngestMetrics.Signal.TRACES, "traces", convertMillis, timer.lapMillis(),
                rows.count(), export.bytes()));
        broadcast(project, permission, rows, export.bytes());
        OtlpHttp.respond(c, response(converted.invalidSpans(), notStored.size()));
    }

    private Rows withoutHealthchecks(Project project, ConvertedTraces converted) {
        Healthchecks.Filtered filtered = Healthchecks.filter(project, converted.endpoints(), converted.exceptions());
        List<SpanWrite> spans = converted.spans();
        if (!filtered.dropped().isEmpty()) {
            Set<SpanKey> retained = new HashSet<>();
            filtered.endpoints().forEach(row -> retained.add(new SpanKey(row.traceId(), row.spanId())));
            converted.tasks().forEach(row -> retained.add(new SpanKey(row.traceId(), row.spanId())));
            converted.aiTraces().forEach(row -> retained.add(new SpanKey(row.traceId(), row.spanId())));
            spans = Healthchecks.dropSubtrees(spans, filtered.dropped(), retained);
            ingestMetrics.healthchecksDropped(IngestMetrics.Signal.TRACES, filtered.dropped().size());
        }
        return new Rows(spans, filtered.endpoints(), converted.tasks(), converted.exceptions(), converted.aiTraces(),
                converted.conversations());
    }

    private static Rows permitted(Rows rows, IngestPermission permission) {
        List<ExceptionStackTrace> exceptions = permission.exceptions() ? rows.exceptions() : List.of();
        return permission.data()
                ? new Rows(rows.spans(), rows.endpoints(), rows.tasks(), exceptions, rows.aiTraces(), rows.conversations())
                : new Rows(List.of(), List.of(), List.of(), exceptions, List.of(), List.of());
    }

    private static Set<SpanKey> keys(List<SpanOwner> spans) {
        return spans.stream().map(span -> new SpanKey(span.traceId(), span.spanId())).collect(Collectors.toSet());
    }

    /**
     * Runs the writes at the same time, since each may wait for the store to flush. A failed one does not keep the others
     * out: the retry stores the rows that did land a second time, and span reads deduplicate. Returns the first that failed.
     *
     * @param notStored receives the spans the store dropped while writing
     */
    private Write store(Project project, Rows rows, SpanInsert insert, List<SpanOwner> notStored) throws InterruptedException {
        List<Write> writes = new ArrayList<>();
        long begun = System.nanoTime();
        try (ExecutorService tables = Executors.newVirtualThreadPerTaskExecutor()) {
            writes.add(Write.start(tables, begun, "spans", () -> notStored.addAll(insert.write().run())));
            writes.add(Write.start(tables, begun, "endpoints", () -> endpointRepository.insert(rows.endpoints())));
            writes.add(Write.start(tables, begun, "tasks", () -> taskRepository.insert(rows.tasks())));
            writes.add(Write.start(tables, begun, "exceptions", () -> exceptionRepository.insert(rows.exceptions())));
            if (!rows.aiTraces().isEmpty()) {
                writes.add(Write.start(tables, begun, "ai traces", () -> aiTraceRepository.insert(rows.aiTraces())));
            }
        }
        if (writes.getFirst().failure() == null) {
            noteCaptures(project, rows.spans(), keys(notStored));
        }
        // The payloads are read through the AI trace rows, so they are written whenever those rows were.
        if (!rows.aiTraces().isEmpty() && writes.getLast().failure() == null && !rows.conversations().isEmpty()) {
            Thread.ofVirtual().name("ai-conversations").start(() -> rows.conversations().forEach(this::store));
        }
        for (Write write : writes) {
            if (write.failure() != null) {
                return write;
            }
        }
        return null;
    }

    private void noteCaptures(Project project, List<SpanWrite> spans, Set<SpanKey> notStored) {
        captureProgress.dataReceived(project.id(), spans.stream()
                .filter(span -> !notStored.contains(new SpanKey(span.traceId(), span.spanId())))
                .map(span -> Attributes.string(span.otlp().getAttributesList(), CaptureProgress.IDS_ATTRIBUTE))
                .filter(ids -> !ids.isEmpty()).toList());
    }

    private void store(AiSpan.Conversation conversation) {
        try {
            objectStore.write(conversation.storageKey(), conversation.content());
        } catch (IOException | RuntimeException e) {
            Log.error("failed to write AI trace conversation (key=" + conversation.storageKey() + ")", e);
        }
    }

    private void broadcast(Project project, IngestPermission permission, Rows rows, int bytes) {
        if (project.organizationId() == null) {
            return;
        }
        ReportEvent event = ReportEvent.of(project.organizationId(), project.id())
                .withAiTraces(rows.aiTraces()).withExceptions(rows.exceptions());
        reportHooks.broadcast(permission.data() ? event.withData(rows.endpoints().size(), rows.tasks().size(), bytes) : event);
    }

    private static ExportTraceServiceResponse response(long invalid, int notStored) {
        if (invalid + notStored == 0) {
            return ExportTraceServiceResponse.getDefaultInstance();
        }
        List<String> reasons = new ArrayList<>();
        if (invalid > 0) {
            reasons.add(invalid + " spans need valid non-zero trace and span IDs");
        }
        if (notStored > 0) {
            reasons.add(notStored + " spans could not be stored");
        }
        return ExportTraceServiceResponse.newBuilder().setPartialSuccess(ExportTracePartialSuccess.newBuilder()
                .setRejectedSpans(invalid + notStored).setErrorMessage(String.join("; ", reasons))).build();
    }
}
