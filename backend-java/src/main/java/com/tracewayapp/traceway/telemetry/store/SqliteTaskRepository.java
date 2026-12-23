package com.tracewayapp.traceway.telemetry.store;

import com.tracewayapp.traceway.telemetry.model.Task;

import java.util.List;

public final class SqliteTaskRepository implements TaskRepository {
    @Override
    public void insert(List<Task> tasks) {
        SqliteInserts.insert("tasks_v2", """
                id, project_id, task_name, duration, recorded_at, client_ip, attributes, app_version, server_name, trace_id, \
                span_id, parent_span_id, is_root""", tasks, t -> new Object[] {
                    t.id(), t.projectId(), t.taskName(), t.duration(), t.recordedAt(), t.clientIP(),
                    SqliteInserts.json(t.attributes()), t.appVersion(), t.serverName(), t.traceId(), t.spanId(),
                    t.parentSpanId(), t.isRoot()});
    }
}
