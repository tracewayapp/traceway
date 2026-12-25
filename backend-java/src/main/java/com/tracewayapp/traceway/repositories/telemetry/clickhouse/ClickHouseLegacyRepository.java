package com.tracewayapp.traceway.repositories.telemetry.clickhouse;

import com.tracewayapp.traceway.config.ClickHouseStorage;
import com.tracewayapp.traceway.db.clickhouse.ResultRows;
import com.tracewayapp.traceway.models.moveover.LegacyException;
import com.tracewayapp.traceway.models.moveover.LegacySpan;
import com.tracewayapp.traceway.models.moveover.Slice;
import com.tracewayapp.traceway.models.telemetry.AiTrace;
import com.tracewayapp.traceway.models.telemetry.Endpoint;
import com.tracewayapp.traceway.models.telemetry.ExceptionStackTrace;
import com.tracewayapp.traceway.models.telemetry.Task;
import com.tracewayapp.traceway.repositories.telemetry.LegacyRepository;
import com.tracewayapp.traceway.repositories.telemetry.LegacyTable;
import com.tracewayapp.traceway.repositories.telemetry.Sql;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import org.springframework.stereotype.Repository;

@Repository
@ClickHouseStorage
public class ClickHouseLegacyRepository implements LegacyRepository {
    private static final int IDS_PER_QUERY = 1000;

    private final ClickHouseSql clickHouseSql;

    ClickHouseLegacyRepository(ClickHouseSql clickHouseSql) {
        this.clickHouseSql = clickHouseSql;
    }

    @Override
    public List<Endpoint> findEndpoints(Page page) {
        return read(LegacyTable.ENDPOINTS, page, ClickHouseLegacyRepository::endpoint);
    }

    @Override
    public List<Task> findTasks(Page page) {
        return read(LegacyTable.TASKS, page, ClickHouseLegacyRepository::task);
    }

    @Override
    public List<AiTrace> findAiTraces(Page page) {
        return read(LegacyTable.AI_TRACES, page, ClickHouseLegacyRepository::aiTrace);
    }

    @Override
    public List<LegacyException> findExceptions(Page page) {
        return read(LegacyTable.EXCEPTIONS, page, ClickHouseLegacyRepository::exception);
    }

    @Override
    public List<LegacySpan> findSpans(Page page) {
        return read(LegacyTable.SPANS, page, ClickHouseLegacyRepository::span);
    }

    private static Sql in(String columns, String table, Slice slice) {
        return Sql.of("SELECT " + columns + " FROM " + table + " WHERE recorded_at >= ? AND recorded_at < ?", slice.from(), slice.to());
    }

    /** NULL has no place in an order, so a page is ordered by the text of the whole row. */
    private <T> List<T> read(LegacyTable table, Page page, ClickHouseSql.Mapper<T> mapper) {
        Sql sql = in(table.columns(), table.source(), page.slice())
                .addIf(page.offset() != null, " ORDER BY toJSONString(tuple(" + table.columns() + "))")
                .add(" LIMIT ?", page.limit()).addIf(page.offset() != null, " OFFSET ?", page.offset());
        return clickHouseSql.list(sql, mapper);
    }

    @Override
    public Owners findOwners(Collection<UUID> ids, Slice slice) {
        Owners owners = new Owners(new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
        inChunks(ids, chunk -> {
            owners.endpoints().addAll(byIds(LegacyTable.ENDPOINTS, chunk, slice, ClickHouseLegacyRepository::endpoint));
            owners.tasks().addAll(byIds(LegacyTable.TASKS, chunk, slice, ClickHouseLegacyRepository::task));
            owners.aiTraces().addAll(byIds(LegacyTable.AI_TRACES, chunk, slice, ClickHouseLegacyRepository::aiTrace));
        });
        return owners;
    }

    private <T> List<T> byIds(LegacyTable table, List<UUID> ids, Slice slice, ClickHouseSql.Mapper<T> mapper) {
        return clickHouseSql.list(in(table.columns(), table.source(), slice).add(" AND id IN (?)", ids), mapper);
    }

    @Override
    public Optional<Slice> findBounds(LegacyTable table) {
        return Optional.ofNullable(clickHouseSql.first(Sql.of("SELECT count() AS stored, toDateTime64(min(recorded_at), 3, 'UTC')"
                + " AS oldest, toDateTime64(max(recorded_at), 3, 'UTC') AS newest FROM " + table.source()),
                row -> row.number("stored") == 0 ? null : new Slice(row.time("oldest"), row.time("newest"))));
    }

    @Override
    public Set<MovedRow> findMovedRows(LegacyTable table, Collection<UUID> ids, Slice slice) {
        Set<MovedRow> moved = new HashSet<>();
        inChunks(ids, chunk -> moved.addAll(clickHouseSql.list(
                in("project_id, id, trace_id, span_id, recorded_at", table.target(), slice).add(" AND id IN (?)", chunk),
                row -> new MovedRow(row.uuid("project_id"), row.uuid("id"), row.text("trace_id"), row.text("span_id"),
                        row.time("recorded_at")))));
        return moved;
    }

    @Override
    public Set<MovedSpan> findMovedSpans(Collection<String> traceIds, Slice slice) {
        Set<MovedSpan> moved = new HashSet<>();
        inChunks(traceIds, chunk -> moved.addAll(clickHouseSql.list(
                in("project_id, trace_id, span_id", LegacyTable.SPANS.target(), slice).add(" AND trace_id IN (?)", chunk),
                row -> new MovedSpan(row.uuid("project_id"), row.text("trace_id"), row.text("span_id")))));
        return moved;
    }

    @Override
    public Instant stored(LegacyTable table, Instant time) {
        return time.truncatedTo(table == LegacyTable.AI_TRACES ? ChronoUnit.MILLIS : ChronoUnit.MICROS);
    }

    private static <T> void inChunks(Collection<T> values, Consumer<List<T>> work) {
        List<T> all = List.copyOf(values);
        for (int start = 0; start < all.size(); start += IDS_PER_QUERY) {
            work.accept(all.subList(start, Math.min(start + IDS_PER_QUERY, all.size())));
        }
    }

    private static Endpoint endpoint(ResultRows row) {
        return new Endpoint(row.uuid("id"), row.uuid("project_id"), row.text("endpoint"), row.number("duration"),
                row.time("recorded_at"), row.integer("status_code"), row.integer("body_size"), row.text("client_ip"), attributes(row),
                row.text("app_version"), row.text("server_name"), row.text("distributed_trace_id"), row.text("span_id"), "",
                row.flag("is_stream"), row.flag("is_root"));
    }

    private static Task task(ResultRows row) {
        return new Task(row.uuid("id"), row.uuid("project_id"), row.text("task_name"), row.number("duration"),
                row.time("recorded_at"), row.text("client_ip"), attributes(row), row.text("app_version"), row.text("server_name"),
                row.text("distributed_trace_id"), row.text("span_id"), "", row.flag("is_root"));
    }

    private static AiTrace aiTrace(ResultRows row) {
        return new AiTrace(row.uuid("id"), row.uuid("project_id"), row.time("recorded_at"), row.number("duration"),
                row.integer("status_code"), row.text("model"), row.text("response_model"), row.text("provider"),
                row.text("operation"), row.number("input_tokens"), row.number("output_tokens"), row.number("total_tokens"),
                row.number("cached_tokens"), row.number("reasoning_tokens"), row.decimal("input_cost"), row.decimal("output_cost"),
                row.decimal("total_cost"), row.text("trace_name"), row.text("user_id"), row.text("finish_reason"),
                row.text("server_name"), row.text("app_version"), row.text("storage_key"), attributes(row),
                row.text("distributed_trace_id"), "", "", row.flag("is_root"), row.text("conversation_id"),
                row.number("tool_call_count"), names(row, "tool_names"), row.flag("flagged"), names(row, "flagged_terms"));
    }

    private static List<String> names(ResultRows row, String column) {
        List<String> names = row.csv(column);
        return names == null ? List.of() : names;
    }

    private static LegacyException exception(ResultRows row) {
        return new LegacyException(new ExceptionStackTrace(row.uuid("id"), row.uuid("project_id"), row.text("trace_id"), "",
                row.text("trace_type"), row.text("exception_hash"), row.text("stack_trace"), row.time("recorded_at"), attributes(row),
                row.text("app_version"), row.text("server_name"), row.flag("is_message"), row.uuid("session_id")),
                row.text("distributed_trace_id"));
    }

    private static LegacySpan span(ResultRows row) {
        return new LegacySpan(row.uuid("project_id"), row.uuid("id"), row.uuid("trace_id"), row.text("parent_span_id"),
                row.text("name"), row.time("start_time"), row.number("duration"), row.time("recorded_at"), attributes(row));
    }

    private static Map<String, String> attributes(ResultRows row) {
        Map<String, String> attributes = row.map("attributes");
        return attributes == null ? Map.of() : attributes;
    }
}
