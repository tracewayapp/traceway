package com.tracewayapp.traceway.telemetry.store;

import com.tracewayapp.traceway.telemetry.model.Task;

import java.util.List;

/** tasks_v2. */
public interface TaskRepository {
    void insert(List<Task> tasks);
}
