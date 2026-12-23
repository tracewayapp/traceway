package com.tracewayapp.traceway.telemetry.store;

import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.telemetry.model.Task;

import java.util.List;

/** tasks_v2. */
public interface TaskRepository {
    static TaskRepository get() {
        return Repositories.get(TaskRepository.class);
    }

    void insert(List<Task> tasks);
}
