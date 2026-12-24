package com.tracewayapp.traceway.telemetry.read;

import com.tracewayapp.traceway.queries.text.GoSort;
import com.tracewayapp.traceway.telemetry.model.Task;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@Singleton
public final class EmbeddedTaskReads implements TaskReads {
    private static final String COLUMNS = "id, project_id, task_name, duration, recorded_at, client_ip, attributes, app_version,"
            + " server_name, trace_id, span_id, parent_span_id";
    private static final Set<String> SORTABLE = Set.of("recorded_at", "duration");
    /** The orders that need every group's percentiles before a page can be cut. */
    private static final Set<String> SORTED_BY_PERCENTILE = Set.of("p50_duration", "p95_duration", "impact");

    private final EmbeddedSql embeddedSql;
    private final EmbeddedDialect dialect;

    @Inject
    public EmbeddedTaskReads(EmbeddedSql embeddedSql, EmbeddedDialect dialect) {
        this.embeddedSql = embeddedSql;
        this.dialect = dialect;
    }

    private static Task task(Row row, boolean isRoot) throws SQLException {
        return new Task(row.uuid("id"), row.uuid("project_id"), row.text("task_name"), row.number("duration"),
                row.time("recorded_at"), row.text("client_ip"), row.map("attributes"), row.text("app_version"),
                row.text("server_name"), row.text("trace_id"), row.text("span_id"), row.text("parent_span_id"), isRoot);
    }

    private static Sql select(String columns, Sql where) {
        return Sql.of("SELECT " + columns + " FROM tasks_v2 WHERE ").add(where);
    }

    private Page<Task> page(Sql where, Page.Request page, String orderBy) {
        long total = embeddedSql.number(select("COUNT(*)", where));
        return new Page<>(embeddedSql.list(select(COLUMNS, where).add(" ORDER BY " + orderBy + " LIMIT ? OFFSET ?", page.size(),
                page.offset()), row -> task(row, false)), total);
    }

    @Override
    public Page<Task> list(Window window, Page.Request page, String orderBy) {
        return page(window.where(), page, new SortOrder(orderBy, "").column(SORTABLE, "recorded_at") + " DESC");
    }

    @Override
    public Page<Task> ofTask(Window window, String task, Page.Request page, SortOrder order) {
        return page(window.where().add(" AND task_name = ?", task), page,
                order.column(SORTABLE, "recorded_at") + " " + order.keyword());
    }

    @Override
    public Page<Stats> grouped(Window window, NameFilter filter, Page.Request page, SortOrder order) {
        record Group(String name, long count, double avgDuration, Instant lastSeen, boolean hasRoot, boolean hasNonRoot) {}
        Sql where = window.where().add(filter.and("", "task_name"));
        long total = embeddedSql.number(select("COUNT(DISTINCT task_name)", where));
        boolean sortHere = SORTED_BY_PERCENTILE.contains(order.by());
        Sql query = select("task_name, COUNT(*) AS count, AVG(duration) AS avg_duration, MAX(recorded_at) AS last_seen,"
                + " MAX(is_root) AS has_root, MAX(CASE WHEN is_root = 0 THEN 1 ELSE 0 END) AS has_non_root", where)
                .add(" GROUP BY task_name");
        if (!sortHere) {
            query.add(" ORDER BY " + order.column(Set.of("count", "last_seen"), "count") + " " + order.keyword()
                    + " LIMIT ? OFFSET ?", page.size(), page.offset());
        }
        List<Group> groups = embeddedSql.list(query, row -> new Group(row.text("task_name"), row.number("count"), row
                .decimal("avg_duration"),
                row.time("last_seen"), row.flag("has_root"), row.flag("has_non_root")));
        if (groups.isEmpty()) {
            return new Page<>(null, total);
        }
        Sql ofGroups = select("task_name AS name, duration", where);
        if (!sortHere) {
            ofGroups.add(" AND task_name IN ").addIn(groups.stream().map(Group::name).toList());
        }
        Map<String, double[]> percentiles = dialect.percentilesByName(ofGroups, 0.5, 0.95);
        List<Stats> stats = groups.stream().map(group -> {
            double[] own = percentiles.getOrDefault(group.name, new double[2]);
            return new Stats(group.name, group.count, (long) own[0], (long) own[1],
                    (long) group.avgDuration, group.lastSeen, group.hasRoot, group.hasNonRoot);
        }).collect(Collectors.toList());
        if (!sortHere) {
            return new Page<>(stats, total);
        }
        Comparator<Stats> comparator = switch (order.by()) {
            case "p50_duration" -> Comparator.comparingLong(Stats::p50Duration);
            case "p95_duration" -> Comparator.comparingLong(Stats::p95Duration);
            default -> Comparator.comparingDouble(s -> (double) s.count() * (double) (s.p95Duration() - s.p50Duration()));
        };
        Comparator<Stats> sorted = order.ascending() ? comparator : comparator.reversed();
        GoSort.sort(stats, (a, b) -> sorted.compare(a, b) < 0);
        return new Page<>(Ordering.page(stats, page), total);
    }

    @Override
    public DetailStats stats(Window window, String task) {
        Sql where = window.where().add(" AND task_name = ?", task);
        double[] percentiles = dialect.percentiles(select("duration", where), 0.5, 0.95, 0.99);
        return embeddedSql.first(select("COUNT(*) AS count, COALESCE(AVG(duration) / 1000000.0, 0) AS avg_ms", where),
                row -> new DetailStats(row.number("count"), row.decimal("avg_ms"), percentiles[0] / 1e6,
                        percentiles[1] / 1e6, percentiles[2] / 1e6,
                        row.number("count") / window.minutes()));
    }

    @Override
    public Optional<Task> find(UUID projectId, UUID id, Instant recordedAt) {
        Sql where = Sql.of("project_id = ? AND id = ?", projectId, id);
        if (recordedAt != null) {
            where.add(Window.around(recordedAt, Window.TRACE));
        }
        return Optional.ofNullable(embeddedSql.first(select(COLUMNS + ", is_root", where).add(" LIMIT 1"),
                row -> task(row, row.flag("is_root"))));
    }

    @Override
    public List<Task> ofTrace(String traceId, List<UUID> projectIds, Instant recordedAt) {
        return embeddedSql.list(select(COLUMNS + ", is_root", Sql.of("trace_id = ? AND project_id IN ", traceId).addIn(projectIds)
                .add(Window.around(recordedAt, Window.DISTRIBUTED_TRACE))).add(" ORDER BY recorded_at ASC"),
                row -> task(row, row.flag("is_root")));
    }
}
