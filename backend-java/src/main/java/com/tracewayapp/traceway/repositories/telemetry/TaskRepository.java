package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.models.telemetry.Task;
import java.util.List;

/** tasks_v2. */
public interface TaskRepository {
    void insert(List<Task> tasks);
}
