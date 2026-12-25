package com.tracewayapp.traceway.repositories.telemetry.embedded;

import com.tracewayapp.traceway.config.EmbeddedStorage;
import com.tracewayapp.traceway.models.telemetry.Task;
import com.tracewayapp.traceway.repositories.telemetry.AttributeText;
import com.tracewayapp.traceway.repositories.telemetry.TaskRepository;
import java.util.List;
import org.springframework.stereotype.Repository;

@Repository
@EmbeddedStorage
class EmbeddedTaskRepository implements TaskRepository {
    private static final TableRows<Task> TASKS = new TableRows<>("tasks_v2", """
            id, project_id, task_name, duration, recorded_at, client_ip, attributes, app_version, server_name, trace_id, \
            span_id, parent_span_id, is_root""", t -> new Object[] {
                t.id(), t.projectId(), t.taskName(), t.duration(), t.recordedAt(), t.clientIP(),
                AttributeText.json(t.attributes()), t.appVersion(), t.serverName(), t.traceId(), t.spanId(), t.parentSpanId(),
                t.isRoot()});

    private final RowWriter writer;

    EmbeddedTaskRepository(RowWriter writer) {
        this.writer = writer;
    }

    @Override
    public void insert(List<Task> tasks) {
        writer.write(TASKS, tasks);
    }
}
