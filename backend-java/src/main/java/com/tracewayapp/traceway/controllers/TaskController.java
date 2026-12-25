package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.PageResponse;
import com.tracewayapp.traceway.dto.telemetry.ListRequest;
import com.tracewayapp.traceway.dto.telemetry.RecordedAtHint;
import com.tracewayapp.traceway.dto.telemetry.RootListRequest;
import com.tracewayapp.traceway.dto.telemetry.TaskDetailResponse;
import com.tracewayapp.traceway.dto.telemetry.TaskResponse;
import com.tracewayapp.traceway.dto.telemetry.TaskRunsResponse;
import com.tracewayapp.traceway.models.telemetry.TaskStats;
import com.tracewayapp.traceway.security.AgentAccess;
import com.tracewayapp.traceway.security.CurrentProject;
import com.tracewayapp.traceway.security.ProjectAccess;
import com.tracewayapp.traceway.services.telemetry.TaskService;
import com.tracewayapp.traceway.web.argument.OptionalBody;
import com.tracewayapp.traceway.web.argument.PathId;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** The background tasks of a project and their runs. */
@RestController
@RequestMapping("/api/tasks")
@ProjectAccess
class TaskController {
    private final TaskService taskService;

    TaskController(TaskService taskService) {
        this.taskService = taskService;
    }

    /** Every run. Clients send the filters of the grouped list along, which do not apply here. */
    @PostMapping
    @AgentAccess
    PageResponse<TaskResponse> list(@CurrentProject UUID projectId, @Valid @RequestBody RootListRequest request) {
        ListRequest list = request.list();
        return PageResponse.of(taskService.list(projectId, list).map(TaskResponse::of), list.pagination());
    }

    @PostMapping("/grouped")
    @AgentAccess
    PageResponse<TaskStats> grouped(@CurrentProject UUID projectId, @Valid @RequestBody RootListRequest request) {
        return PageResponse.of(taskService.grouped(projectId, request), request.list().pagination());
    }

    @PostMapping("/task")
    @AgentAccess
    TaskRunsResponse runs(@CurrentProject UUID projectId, @RequestParam(defaultValue = "") String task,
            @Valid @RequestBody ListRequest request) {
        return taskService.runs(projectId, QueryNames.required("task", task), request);
    }

    @PostMapping("/{taskId}")
    @AgentAccess
    TaskDetailResponse get(@CurrentProject UUID projectId, @PathId("taskId") UUID taskId, @OptionalBody RecordedAtHint near) {
        return taskService.get(projectId, taskId, near.at());
    }
}
