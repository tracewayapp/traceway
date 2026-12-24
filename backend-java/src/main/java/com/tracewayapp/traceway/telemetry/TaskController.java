package com.tracewayapp.traceway.telemetry;

import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.Failed;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.telemetry.model.Task;
import com.tracewayapp.traceway.telemetry.read.ExceptionReads;
import com.tracewayapp.traceway.telemetry.read.GraphStatus;
import com.tracewayapp.traceway.telemetry.read.NameFilter;
import com.tracewayapp.traceway.telemetry.read.Page;
import com.tracewayapp.traceway.telemetry.read.SortOrder;
import com.tracewayapp.traceway.telemetry.read.Span;
import com.tracewayapp.traceway.telemetry.read.SpanGraph;
import com.tracewayapp.traceway.telemetry.read.SpanGraphs;
import com.tracewayapp.traceway.telemetry.read.SpanLookup;
import com.tracewayapp.traceway.telemetry.read.TaskReads;
import com.tracewayapp.traceway.telemetry.read.Window;
import com.tracewayapp.traceway.util.Pagination;
import com.tracewayapp.traceway.util.Uuids;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** {@code task.controller.go}, {@code task_detail.controller.go}. */
@Singleton
final class TaskController {
    private final TaskReads taskReads;
    private final ExceptionReads exceptionReads;
    private final SpanGraphs spanGraphs;

    @Inject
    TaskController(TaskReads taskReads, ExceptionReads exceptionReads, SpanGraphs spanGraphs) {
        this.taskReads = taskReads;
        this.exceptionReads = exceptionReads;
        this.spanGraphs = spanGraphs;
    }

    record TaskSearchRequest(Instant fromDate, Instant toDate, String orderBy, String sortDirection, Pagination.Body pagination,
                             String search, String rootFilter) {
        TaskSearchRequest {
            fromDate = Requests.orZero(fromDate);
            toDate = Requests.orZero(toDate);
            pagination = Requests.orInvalid(pagination);
        }
    }

    record TaskInstancesRequest(Instant fromDate, Instant toDate, String orderBy, String sortDirection,
                                Pagination.Body pagination) {
        TaskInstancesRequest {
            fromDate = Requests.orZero(fromDate);
            toDate = Requests.orZero(toDate);
            pagination = Requests.orInvalid(pagination);
        }
    }

    record Instances(List<Task> data, TaskReads.DetailStats stats, Pagination.Info pagination) {}

    record Detail(Task task, GraphStatus spanGraphStatus, List<Span> spans, boolean hasSpans,
                  @OmitEmpty OccurrenceErrors.ThrownException exception, List<OccurrenceErrors.Message> messages) {}

    void list(Ctx c) {
        TaskSearchRequest request = Requests.bind(c, TaskSearchRequest.class);
        if (request == null) {
            return;
        }
        Page.Request page = Requests.page(request.pagination);
        Window window = new Window(AuthContext.projectId(c), request.fromDate, request.toDate);
        c.json(200, Requests.answer(Failed.within("loading tasks", "error loading tasks",
                () -> taskReads.list(window, page, request.orderBy)), page));
    }

    void grouped(Ctx c) {
        TaskSearchRequest request = Requests.bind(c, TaskSearchRequest.class);
        if (request == null) {
            return;
        }
        Page.Request page = Requests.page(request.pagination);
        Window window = new Window(AuthContext.projectId(c), request.fromDate, request.toDate);
        c.json(200, Requests.answer(Failed.within("loading grouped tasks", "error loading stats by name",
                () -> taskReads.grouped(window, new NameFilter(request.search, request.rootFilter, ""), page,
                        new SortOrder(request.orderBy, request.sortDirection))), page));
    }

    void ofTask(Ctx c) {
        String task = Requests.requiredName(c, "task");
        TaskInstancesRequest request = task == null ? null : Requests.bind(c, TaskInstancesRequest.class);
        if (request == null) {
            return;
        }
        Window window = new Window(AuthContext.projectId(c), request.fromDate, request.toDate);
        Page.Request page = Requests.page(request.pagination);
        Page<Task> found = Failed.within("loading task instances", "error loading tasks by name",
                () -> taskReads.ofTask(window, task, page, new SortOrder(request.orderBy, request.sortDirection)));
        TaskReads.DetailStats stats;
        try {
            stats = Failed.within("loading task stats", "error loading task stats", () -> taskReads.stats(window, task));
        } catch (IllegalStateException e) {
            c.error(e);
            stats = null;
        }
        c.json(200, new Instances(found.rows(), stats, Requests.pagination(page, found.total())));
    }

    void detail(Ctx c) {
        UUID projectId = AuthContext.projectId(c);
        UUID id = Uuids.parse(c.param("taskId"));
        if (id == null) {
            c.json(400, GoJson.error("Invalid taskId"));
            return;
        }
        Optional<Task> found = Failed.within("loading task", "error loading task",
                () -> Requests.findNear(c, at -> taskReads.find(projectId, id, at)));
        if (found.isEmpty()) {
            c.json(404, GoJson.error("Task not found"));
            return;
        }
        Task task = found.get();
        SpanLookup lookup = SpanLookup.under(projectId, task.traceId(), task.spanId(), task.recordedAt());
        SpanGraph graph = Failed.within("loading spans", "error loading spans", () -> spanGraphs.under(lookup));
        OccurrenceErrors errors = Failed.within("loading exceptions", "error loading allExceptions",
                () -> OccurrenceErrors.under(exceptionReads, lookup, graph.spans()));
        c.json(200, new Detail(task, graph.status(), graph.spans(), !graph.spans().isEmpty(), errors.exception(),
                errors.messages()));
    }
}
