package com.tracewayapp.traceway.repositories.telemetry.clickhouse;

import com.tracewayapp.traceway.config.ClickHouseStorage;
import com.tracewayapp.traceway.db.clickhouse.ResultRows;
import com.tracewayapp.traceway.models.telemetry.Page;
import com.tracewayapp.traceway.models.telemetry.Task;
import com.tracewayapp.traceway.models.telemetry.TaskStats;
import com.tracewayapp.traceway.models.telemetry.TaskSummary;
import com.tracewayapp.traceway.models.telemetry.search.NameFilter;
import com.tracewayapp.traceway.models.telemetry.search.SortOrder;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import com.tracewayapp.traceway.repositories.telemetry.Sql;
import com.tracewayapp.traceway.repositories.telemetry.TaskReads;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Repository;

@Repository
@ClickHouseStorage
public class ClickHouseTaskReads implements TaskReads {
    private static final String COLUMNS = "id, project_id, task_name, duration, recorded_at, client_ip, attributes, app_version,"
            + " server_name, trace_id, span_id, parent_span_id";
    private static final Set<String> SORTABLE = Set.of("recorded_at", "duration");
    private static final Set<String> GROUPS_SORTABLE = Set.of("count", "p50_duration", "p95_duration", "avg_duration", "last_seen");
    private static final String IMPACT = "count * (p95_duration - p50_duration)";

    private final ClickHouseSql clickHouseSql;

    ClickHouseTaskReads(ClickHouseSql clickHouseSql) {
        this.clickHouseSql = clickHouseSql;
    }

    private static Task task(ResultRows row, boolean isRoot) {
        return new Task(row.uuid("id"), row.uuid("project_id"), row.text("task_name"), row.number("duration"),
                row.time("recorded_at"), row.text("client_ip"), row.map("attributes"), row.text("app_version"),
                row.text("server_name"), row.text("trace_id"), row.text("span_id"), row.text("parent_span_id"), isRoot);
    }

    private static Sql select(String columns, Sql where) {
        return Sql.of("SELECT " + columns + " FROM tasks_v2 WHERE ").add(where);
    }

    private Page<Task> page(Sql where, Page.Request page, String orderBy) {
        long total = clickHouseSql.number(select("count()", where));
        return new Page<>(clickHouseSql.list(select(COLUMNS, where)
                .add(" ORDER BY " + orderBy + " LIMIT ? OFFSET ?", page.size(), page.offset()), row -> task(row, false)), total);
    }

    @Override
    public Page<Task> list(Window window, Page.Request page, String orderBy) {
        return page(Sql.within(window), page, new SortOrder(orderBy, "").column(SORTABLE, "recorded_at") + " DESC");
    }

    @Override
    public Page<Task> ofTask(Window window, String task, Page.Request page, SortOrder order) {
        return page(Sql.within(window).add(" AND task_name = ?", task), page,
                order.column(SORTABLE, "recorded_at") + " " + order.keyword());
    }

    @Override
    public Page<TaskStats> grouped(Window window, NameFilter filter, Page.Request page, SortOrder order) {
        Sql where = Sql.within(window).add(ClickHouseConditions.named(filter, "", "task_name"));
        List<TaskStats> tasks = clickHouseSql.list(select("task_name, count() AS count, quantile(0.5)(duration) AS p50_duration,"
                + " quantile(0.95)(duration) AS p95_duration, avg(duration) AS avg_duration, max(recorded_at) AS last_seen,"
                + " max(is_root) AS has_root, max(if(is_root = 0, 1, 0)) AS has_non_root", where)
                .add(" GROUP BY task_name ORDER BY " + order.column(GROUPS_SORTABLE, IMPACT) + " " + order.keyword()
                        + " LIMIT ? OFFSET ?", page.size(), page.offset()), row ->
                new TaskStats(row.text("task_name"), row.number("count"), row.number("p50_duration"), row.number("p95_duration"),
                        row.number("avg_duration"), row.time("last_seen"), row.flag("has_root"), row.flag("has_non_root")));
        return new Page<>(tasks, page.isAll(tasks) ? tasks.size() : clickHouseSql.number(select("uniq(task_name)", where)));
    }

    @Override
    public TaskSummary stats(Window window, String task) {
        // Without runs the average and the quantiles are NaN, which JSON cannot hold.
        return clickHouseSql.first(select("""
                count() AS total, ifNotFinite(avg(duration) / 1000000, 0) AS avg_ms,
                ifNotFinite(quantile(0.5)(duration) / 1000000, 0) AS p50_ms,
                ifNotFinite(quantile(0.95)(duration) / 1000000, 0) AS p95_ms,
                ifNotFinite(quantile(0.99)(duration) / 1000000, 0) AS p99_ms""",
                Sql.within(window).add(" AND task_name = ?", task)), row ->
                new TaskSummary(row.number("total"), row.decimal("avg_ms"), row.decimal("p50_ms"), row.decimal("p95_ms"),
                        row.decimal("p99_ms"), row.number("total") / window.minutes()));
    }

    @Override
    public Optional<Task> find(UUID projectId, UUID id, Instant recordedAt) {
        Sql where = Sql.of("project_id = ? AND id = ?", projectId, id);
        if (recordedAt != null) {
            where.add(Sql.around(recordedAt, Window.TRACE));
        }
        return Optional.ofNullable(clickHouseSql.first(select(COLUMNS + ", is_root", where).add(" LIMIT 1"),
                row -> task(row, row.flag("is_root"))));
    }

    @Override
    public List<Task> ofTrace(String traceId, List<UUID> projectIds, Instant recordedAt) {
        return clickHouseSql.list(select(COLUMNS + ", is_root", Sql.of("trace_id = ? AND project_id IN (?)", traceId, projectIds)
                .add(Sql.around(recordedAt, Window.DISTRIBUTED_TRACE))).add(" ORDER BY recorded_at ASC"),
                row -> task(row, row.flag("is_root")));
    }
}
