package com.tracewayapp.traceway.repositories.telemetry.clickhouse;

import com.tracewayapp.traceway.config.ClickHouseStorage;
import com.tracewayapp.traceway.db.clickhouse.InsertStatement;
import com.tracewayapp.traceway.db.clickhouse.Partition;
import com.tracewayapp.traceway.models.telemetry.Task;
import com.tracewayapp.traceway.repositories.telemetry.AttributeText;
import com.tracewayapp.traceway.repositories.telemetry.TaskRepository;
import java.util.List;
import org.springframework.stereotype.Repository;

@Repository
@ClickHouseStorage
public class ClickHouseTaskRepository implements TaskRepository {
    private static final InsertStatement INSERT = InsertStatement.of("tasks_v2", """
            id, project_id, task_name, duration, recorded_at, client_ip, attributes, app_version, server_name, trace_id, \
            span_id, parent_span_id, is_root""", Partition.daily("recorded_at"));

    private final ClickHouseInserts clickHouseInserts;

    ClickHouseTaskRepository(ClickHouseInserts clickHouseInserts) {
        this.clickHouseInserts = clickHouseInserts;
    }

    @Override
    public void insert(List<Task> tasks) {
        clickHouseInserts.insert(INSERT, tasks, t -> new Object[] {
            t.id(), t.projectId(), t.taskName(), t.duration(), t.recordedAt(), t.clientIP(),
            AttributeText.json(t.attributes()), t.appVersion(), t.serverName(), t.traceId(), t.spanId(),
            t.parentSpanId(), t.isRoot(),
        });
    }
}
