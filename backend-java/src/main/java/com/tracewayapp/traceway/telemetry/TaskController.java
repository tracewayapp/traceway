package com.tracewayapp.traceway.telemetry;

import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.telemetry.model.Task;
import com.tracewayapp.traceway.telemetry.read.GraphStatus;
import com.tracewayapp.traceway.telemetry.read.Loading;
import com.tracewayapp.traceway.telemetry.read.NameFilter;
import com.tracewayapp.traceway.telemetry.read.Page;
import com.tracewayapp.traceway.telemetry.read.SortOrder;
import com.tracewayapp.traceway.telemetry.read.Span;
import com.tracewayapp.traceway.telemetry.read.SpanGraph;
import com.tracewayapp.traceway.telemetry.read.SpanGraphs;
import com.tracewayapp.traceway.telemetry.read.SpanLookup;
import com.tracewayapp.traceway.telemetry.read.TaskReads;
import com.tracewayapp.traceway.telemetry.read.TelemetryReadException;
import com.tracewayapp.traceway.telemetry.read.Window;
import com.tracewayapp.traceway.util.Pagination;
import com.tracewayapp.traceway.util.Uuids;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** {@code task.controller.go}, {@code task_detail.controller.go}. */
final class TaskController {
    private TaskController() {}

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

    static void list(Ctx c) {
        TaskSearchRequest request = Requests.bind(c, TaskSearchRequest.class);
        if (request == null) {
            return;
        }
        Page.Request page = Requests.page(request.pagination);
        Window window = new Window(AuthContext.projectId(c), request.fromDate, request.toDate);
        c.json(200, Requests.answer(Loading.of("loading tasks", "error loading tasks",
                () -> TaskReads.get().list(window, page, request.orderBy)), page));
    }

    static void grouped(Ctx c) {
        TaskSearchRequest request = Requests.bind(c, TaskSearchRequest.class);
        if (request == null) {
            return;
        }
        Page.Request page = Requests.page(request.pagination);
        Window window = new Window(AuthContext.projectId(c), request.fromDate, request.toDate);
        c.json(200, Requests.answer(Loading.of("loading grouped tasks", "error loading stats by name",
                () -> TaskReads.get().grouped(window, new NameFilter(request.search, request.rootFilter, ""), page,
                        new SortOrder(request.orderBy, request.sortDirection))), page));
    }

    static void ofTask(Ctx c) {
        String task = Requests.requiredName(c, "task");
        TaskInstancesRequest request = task == null ? null : Requests.bind(c, TaskInstancesRequest.class);
        if (request == null) {
            return;
        }
        Window window = new Window(AuthContext.projectId(c), request.fromDate, request.toDate);
        Page.Request page = Requests.page(request.pagination);
        Page<Task> found = Loading.of("loading task instances", "error loading tasks by name",
                () -> TaskReads.get().ofTask(window, task, page, new SortOrder(request.orderBy, request.sortDirection)));
        TaskReads.DetailStats stats;
        try {
            stats = Loading.of("loading task stats", "error loading task stats", () -> TaskReads.get().stats(window, task));
        } catch (TelemetryReadException e) {
            c.error(e);
            stats = null;
        }
        c.json(200, new Instances(found.rows(), stats, Requests.pagination(page, found.total())));
    }

    static void detail(Ctx c) {
        UUID projectId = AuthContext.projectId(c);
        UUID id = Uuids.parse(c.param("taskId"));
        if (id == null) {
            c.json(400, GoJson.error("Invalid taskId"));
            return;
        }
        Optional<Task> found = Loading.of("loading task", "error loading task",
                () -> Requests.findNear(c, at -> TaskReads.get().find(projectId, id, at)));
        if (found.isEmpty()) {
            c.json(404, GoJson.error("Task not found"));
            return;
        }
        Task task = found.get();
        SpanLookup lookup = SpanLookup.under(projectId, task.traceId(), task.spanId(), task.recordedAt());
        SpanGraph graph = Loading.of("loading spans", "error loading spans", () -> SpanGraphs.under(lookup));
        OccurrenceErrors errors = Loading.of("loading exceptions", "error loading allExceptions",
                () -> OccurrenceErrors.under(lookup, graph.spans()));
        c.json(200, new Detail(task, graph.status(), graph.spans(), !graph.spans().isEmpty(), errors.exception(),
                errors.messages()));
    }
}
