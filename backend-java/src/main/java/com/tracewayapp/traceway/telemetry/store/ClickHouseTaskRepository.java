package com.tracewayapp.traceway.telemetry.store;

import com.tracewayapp.traceway.db.clickhouse.InsertStatement;
import com.tracewayapp.traceway.db.clickhouse.Partition;
import com.tracewayapp.traceway.telemetry.model.Task;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.util.List;

@Singleton
public final class ClickHouseTaskRepository implements TaskRepository {
    private static final InsertStatement INSERT = InsertStatement.of("tasks_v2", """
            id, project_id, task_name, duration, recorded_at, client_ip, attributes, app_version, server_name, trace_id, \
            span_id, parent_span_id, is_root""", Partition.daily("recorded_at"));

    private final ClickHouseInserts clickHouseInserts;

    @Inject
    ClickHouseTaskRepository(ClickHouseInserts clickHouseInserts) {
        this.clickHouseInserts = clickHouseInserts;
    }

    @Override
    public void insert(List<Task> tasks) {
        clickHouseInserts.insert(INSERT, tasks, t -> new Object[] {
            t.id(), t.projectId(), t.taskName(), t.duration(), t.recordedAt(), t.clientIP(),
            EmbeddedTables.json(t.attributes()), t.appVersion(), t.serverName(), t.traceId(), t.spanId(),
            t.parentSpanId(), t.isRoot(),
        });
    }
}
