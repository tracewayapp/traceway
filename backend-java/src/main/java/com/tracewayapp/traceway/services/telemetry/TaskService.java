package com.tracewayapp.traceway.services.telemetry;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.dto.PageResponse;
import com.tracewayapp.traceway.dto.telemetry.ListRequest;
import com.tracewayapp.traceway.dto.telemetry.RootListRequest;
import com.tracewayapp.traceway.dto.telemetry.TaskDetailResponse;
import com.tracewayapp.traceway.dto.telemetry.TaskResponse;
import com.tracewayapp.traceway.dto.telemetry.TaskRunsResponse;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.telemetry.Page;
import com.tracewayapp.traceway.models.telemetry.Task;
import com.tracewayapp.traceway.models.telemetry.TaskStats;
import com.tracewayapp.traceway.models.telemetry.TaskSummary;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.repositories.telemetry.SpanLookup;
import com.tracewayapp.traceway.repositories.telemetry.TaskReads;
import com.tracewayapp.traceway.repositories.telemetry.TelemetryReadException;
import java.time.Instant;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;

/** The background work of a project, by task and run by run. */
@Service
public class TaskService {
    private final TaskReads taskReads;
    private final OccurrenceReader occurrenceReader;

    TaskService(TaskReads taskReads, OccurrenceReader occurrenceReader) {
        this.taskReads = taskReads;
        this.occurrenceReader = occurrenceReader;
    }

    public Page<Task> list(UUID projectId, ListRequest request) {
        try (var _ = Monitoring.startSpan("loading tasks")) {
            return taskReads.list(request.window(projectId), request.page(), request.orderBy());
        }
    }

    public Page<TaskStats> grouped(UUID projectId, RootListRequest request) {
        ListRequest list = request.list();
        try (var _ = Monitoring.startSpan("loading grouped tasks")) {
            return taskReads.grouped(list.window(projectId), request.filter(), list.page(), list.order());
        }
    }

    /** The runs of one task, and all of them added up. */
    public TaskRunsResponse runs(UUID projectId, String task, ListRequest request) {
        Window window = request.window(projectId);
        Page<Task> found;
        try (var _ = Monitoring.startSpan("loading task instances")) {
            found = taskReads.ofTask(window, task, request.page(), request.order());
        }
        PageResponse<TaskResponse> page = PageResponse.of(found.map(TaskResponse::of), request.pagination());
        return new TaskRunsResponse(page.data(), summary(window, task), page.pagination());
    }

    /** Null when it cannot be read, which the list can do without. */
    private @Nullable TaskSummary summary(Window window, String task) {
        try (var _ = Monitoring.startSpan("loading task stats")) {
            return taskReads.stats(window, task);
        } catch (TelemetryReadException e) {
            Log.errorOnSpan("failed to load the stats of task " + task, e);
            return null;
        }
    }

    public TaskDetailResponse get(UUID projectId, UUID id, @Nullable Instant recordedAt) {
        Task task;
        try (var _ = Monitoring.startSpan("loading task")) {
            task = Lookup.near(recordedAt, at -> taskReads.find(projectId, id, at))
                    .orElseThrow(() -> ApiException.notFound("Task not found"));
        }
        return new TaskDetailResponse(TaskResponse.of(task),
                occurrenceReader.read(SpanLookup.under(projectId, task.traceId(), task.spanId(), task.recordedAt())));
    }
}
