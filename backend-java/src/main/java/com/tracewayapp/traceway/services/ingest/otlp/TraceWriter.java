package com.tracewayapp.traceway.services.ingest.otlp;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.models.telemetry.Task;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.repositories.telemetry.AiTraceRepository;
import com.tracewayapp.traceway.repositories.telemetry.EndpointRepository;
import com.tracewayapp.traceway.repositories.telemetry.EndpointRows;
import com.tracewayapp.traceway.repositories.telemetry.ExceptionRepository;
import com.tracewayapp.traceway.repositories.telemetry.SpanInsert;
import com.tracewayapp.traceway.repositories.telemetry.SpanOwner;
import com.tracewayapp.traceway.repositories.telemetry.SpanRepository;
import com.tracewayapp.traceway.repositories.telemetry.SpanRows;
import com.tracewayapp.traceway.repositories.telemetry.SpanWrite;
import com.tracewayapp.traceway.repositories.telemetry.TaskRepository;
import com.tracewayapp.traceway.services.ingest.CaptureProgress;
import com.tracewayapp.traceway.services.ingest.Healthchecks.SpanKey;
import com.tracewayapp.traceway.storage.ObjectStore;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;

/** Stores the rows of a trace export. */
@Service
class TraceWriter {
    private final SpanRepository spanRepository;
    private final EndpointRepository endpointRepository;
    private final TaskRepository taskRepository;
    private final ExceptionRepository exceptionRepository;
    private final AiTraceRepository aiTraceRepository;
    private final CaptureProgress captureProgress;
    private final ObjectStore objectStore;

    TraceWriter(SpanRepository spanRepository, EndpointRepository endpointRepository, TaskRepository taskRepository,
            ExceptionRepository exceptionRepository, AiTraceRepository aiTraceRepository, CaptureProgress captureProgress,
            ObjectStore objectStore) {
        this.spanRepository = spanRepository;
        this.endpointRepository = endpointRepository;
        this.taskRepository = taskRepository;
        this.exceptionRepository = exceptionRepository;
        this.aiTraceRepository = aiTraceRepository;
        this.captureProgress = captureProgress;
        this.objectStore = objectStore;
    }

    /** Null when the store takes spans only as objects. */
    @Nullable SpanRows newSpans(Project project) {
        return spanRepository.newRows(project.id());
    }

    /** Null when the store takes requests only as objects. */
    @Nullable EndpointRows newEndpoints(Project project) {
        return endpointRepository.newRows(project.id());
    }

    /**
     * @param rows      what was stored, without the rows of the spans the store refused before writing
     * @param notStored how many spans were refused, before or while writing
     */
    record Stored(ConvertedTraces rows, int notStored) {}

    private record Write(String rows, Future<?> result) {
        /** Runs {@code insert} on its own thread. */
        static Write start(ExecutorService tables, long begun, String rows, Runnable insert) {
            return new Write(rows, tables.submit(Monitoring.inherit(timed(begun, rows, insert))));
        }

        /** Runs {@code insert} on the thread of the request. */
        static Write run(long begun, String rows, Runnable insert) {
            FutureTask<?> task = new FutureTask<>(timed(begun, rows, insert), null);
            task.run();
            return new Write(rows, task);
        }

        /** Notes on the request span when the rows were stored. */
        private static Runnable timed(long begun, String rows, Runnable insert) {
            return () -> {
                insert.run();
                Monitoring.setAttribute("ingest.traces." + rows.replace(' ', '_') + ".store_ms",
                        String.format(Locale.ROOT, "%.1f", (System.nanoTime() - begun) / 1e6));
            };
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

    /**
     * Runs the writes at the same time, since each may wait for the store to flush. A failed one does not keep the others
     * out: the retry stores the rows that did land a second time, and span reads deduplicate. The first that failed is what
     * the exporter is told.
     */
    Stored store(Project project, ConvertedTraces converted) throws InterruptedException {
        SpanInsert insert = spanRepository.prepareInsert(converted.spans());
        ConvertedTraces rows = converted.withoutRowsOf(keys(insert.rejected()));
        List<SpanOwner> notStored = new ArrayList<>(insert.rejected());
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
        if (!rows.conversations().isEmpty() && writes.getLast().failure() == null) {
            Thread.ofVirtual().name("ai-conversations").start(() -> rows.conversations().forEach(this::store));
        }
        throwFirst(writes);
        return new Stored(rows, notStored.size());
    }

    /** Stores the same tables for spans that came to nothing else. */
    void store(SpanRows spans, EndpointRows endpoints, List<Task> tasks) throws InterruptedException {
        List<Write> writes = new ArrayList<>();
        long begun = System.nanoTime();
        try (ExecutorService tables = Executors.newVirtualThreadPerTaskExecutor()) {
            if (endpoints.count() > 0) {
                writes.add(Write.start(tables, begun, "endpoints", endpoints::insert));
            }
            if (!tasks.isEmpty()) {
                writes.add(Write.start(tables, begun, "tasks", () -> taskRepository.insert(tasks)));
            }
            writes.addFirst(Write.run(begun, "spans", spans::insert));
        }
        throwFirst(writes);
    }

    private static void throwFirst(List<Write> writes) throws InterruptedException {
        for (Write write : writes) {
            if (write.failure() != null) {
                throw StoreFailures.of(write.rows(), write.failure());
            }
        }
    }

    private static Set<SpanKey> keys(List<SpanOwner> spans) {
        return spans.stream().map(span -> new SpanKey(span.traceId(), span.spanId())).collect(Collectors.toSet());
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
}
