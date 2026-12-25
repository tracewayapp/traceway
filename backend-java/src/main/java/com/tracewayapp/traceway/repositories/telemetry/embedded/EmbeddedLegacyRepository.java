package com.tracewayapp.traceway.repositories.telemetry.embedded;

import com.tracewayapp.traceway.config.EmbeddedStorage;
import com.tracewayapp.traceway.db.Database;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.Dialect;
import com.tracewayapp.traceway.models.moveover.LegacyException;
import com.tracewayapp.traceway.models.moveover.LegacySpan;
import com.tracewayapp.traceway.models.moveover.Slice;
import com.tracewayapp.traceway.models.telemetry.AiTrace;
import com.tracewayapp.traceway.models.telemetry.Endpoint;
import com.tracewayapp.traceway.models.telemetry.ExceptionStackTrace;
import com.tracewayapp.traceway.models.telemetry.Task;
import com.tracewayapp.traceway.repositories.telemetry.LegacyRepository;
import com.tracewayapp.traceway.repositories.telemetry.LegacyTable;
import java.sql.ResultSet;
import java.sql.SQLException;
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
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
@EmbeddedStorage
public class EmbeddedLegacyRepository implements LegacyRepository {
    private static final int IDS_PER_QUERY = 500;

    private final JdbcClient jdbc;
    private final Db db;

    public EmbeddedLegacyRepository(@Qualifier("telemetry") JdbcClient jdbc, Db db) {
        this.jdbc = jdbc;
        this.db = db;
    }

    @Override
    public List<Endpoint> findEndpoints(Page page) {
        return read(LegacyTable.ENDPOINTS, page, EmbeddedLegacyRepository::endpoint);
    }

    @Override
    public List<Task> findTasks(Page page) {
        return read(LegacyTable.TASKS, page, EmbeddedLegacyRepository::task);
    }

    @Override
    public List<AiTrace> findAiTraces(Page page) {
        return read(LegacyTable.AI_TRACES, page, EmbeddedLegacyRepository::aiTrace);
    }

    @Override
    public List<LegacyException> findExceptions(Page page) {
        return read(LegacyTable.EXCEPTIONS, page, EmbeddedLegacyRepository::exception);
    }

    @Override
    public List<LegacySpan> findSpans(Page page) {
        return read(LegacyTable.SPANS, page, EmbeddedLegacyRepository::span);
    }

    private <T> List<T> read(LegacyTable table, Page page, Reader<T> reader) {
        String order = page.offset() == null ? "" : " ORDER BY " + table.columns();
        var query = jdbc.sql("SELECT " + table.columns() + " FROM " + table.source()
                        + " WHERE recorded_at >= :from AND recorded_at < :to" + order + " LIMIT :limit OFFSET :offset")
                .param("from", page.slice().from())
                .param("to", page.slice().to())
                .param("limit", page.limit())
                .param("offset", page.offset() == null ? 0 : page.offset());
        return query.query(reader.mapper()).list();
    }

    @Override
    public Owners findOwners(Collection<UUID> ids, Slice slice) {
        Owners owners = new Owners(new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
        inChunks(ids, chunk -> {
            owners.endpoints().addAll(byIds(LegacyTable.ENDPOINTS, chunk, slice, EmbeddedLegacyRepository::endpoint));
            owners.tasks().addAll(byIds(LegacyTable.TASKS, chunk, slice, EmbeddedLegacyRepository::task));
            owners.aiTraces().addAll(byIds(LegacyTable.AI_TRACES, chunk, slice, EmbeddedLegacyRepository::aiTrace));
        });
        return owners;
    }

    private <T> List<T> byIds(LegacyTable table, List<UUID> ids, Slice slice, Reader<T> reader) {
        return within(table.columns(), table.source(), "id", ids, slice, reader);
    }

    @Override
    public Optional<Slice> findBounds(LegacyTable table) {
        return jdbc.sql("SELECT MIN(recorded_at) AS oldest, MAX(recorded_at) AS newest FROM " + table.source())
                        .query((row, _) -> {
                            Instant oldest = time(row, "oldest");
                            return oldest == null ? Optional.<Slice>empty() : Optional.of(new Slice(oldest, time(row, "newest")));
                        })
                        .single();
    }

    @Override
    public Set<MovedRow> findMovedRows(LegacyTable table, Collection<UUID> ids, Slice slice) {
        Set<MovedRow> moved = new HashSet<>();
        inChunks(ids, chunk -> moved.addAll(within("project_id, id, trace_id, span_id, recorded_at", table.target(), "id", chunk, slice,
                row -> new MovedRow(uuid(row, "project_id"), uuid(row, "id"), text(row, "trace_id"), text(row, "span_id"),
                        time(row, "recorded_at")))));
        return moved;
    }

    @Override
    public Set<MovedSpan> findMovedSpans(Collection<String> traceIds, Slice slice) {
        Set<MovedSpan> moved = new HashSet<>();
        inChunks(traceIds, chunk -> moved.addAll(within("project_id, trace_id, span_id", LegacyTable.SPANS.target(), "trace_id", chunk,
                slice, row -> new MovedSpan(uuid(row, "project_id"), text(row, "trace_id"), text(row, "span_id")))));
        return moved;
    }

    private <T> List<T> within(String columns, String table, String key, List<?> values, Slice slice, Reader<T> reader) {
        return jdbc.sql("SELECT " + columns + " FROM " + table
                        + " WHERE recorded_at >= :from AND recorded_at < :to AND " + key + " IN (:values)")
                .param("from", slice.from())
                .param("to", slice.to())
                .param("values", values)
                .query(reader.mapper()).list();
    }

    private static <T> void inChunks(Collection<T> values, Consumer<List<T>> work) {
        List<T> all = List.copyOf(values);
        for (int start = 0; start < all.size(); start += IDS_PER_QUERY) {
            work.accept(all.subList(start, Math.min(start + IDS_PER_QUERY, all.size())));
        }
    }

    /** DuckDB keeps microseconds. */
    @Override
    public Instant stored(LegacyTable table, Instant time) {
        return db.telemetry().dialect() == Dialect.DUCKDB ? time.truncatedTo(ChronoUnit.MICROS) : time;
    }

    private interface Reader<T> {
        T read(ResultSet row) throws SQLException;

        default RowMapper<T> mapper() {
            return (row, _) -> read(row);
        }
    }

    private static Endpoint endpoint(ResultSet row) throws SQLException {
        return new Endpoint(uuid(row, "id"), uuid(row, "project_id"), text(row, "endpoint"), row.getLong("duration"),
                time(row, "recorded_at"), row.getInt("status_code"), row.getInt("body_size"), text(row, "client_ip"),
                attributes(row), text(row, "app_version"), text(row, "server_name"), text(row, "distributed_trace_id"),
                text(row, "span_id"), "", flag(row, "is_stream"), flag(row, "is_root"));
    }

    private static Task task(ResultSet row) throws SQLException {
        return new Task(uuid(row, "id"), uuid(row, "project_id"), text(row, "task_name"), row.getLong("duration"),
                time(row, "recorded_at"), text(row, "client_ip"), attributes(row), text(row, "app_version"),
                text(row, "server_name"), text(row, "distributed_trace_id"), text(row, "span_id"), "",
                flag(row, "is_root"));
    }

    private static AiTrace aiTrace(ResultSet row) throws SQLException {
        return new AiTrace(uuid(row, "id"), uuid(row, "project_id"), time(row, "recorded_at"), row.getLong("duration"),
                row.getInt("status_code"), text(row, "model"), text(row, "response_model"), text(row, "provider"),
                text(row, "operation"), row.getLong("input_tokens"), row.getLong("output_tokens"), row.getLong("total_tokens"),
                row.getLong("cached_tokens"), row.getLong("reasoning_tokens"), row.getDouble("input_cost"),
                row.getDouble("output_cost"), row.getDouble("total_cost"), text(row, "trace_name"), text(row, "user_id"),
                text(row, "finish_reason"), text(row, "server_name"), text(row, "app_version"), text(row, "storage_key"),
                attributes(row), text(row, "distributed_trace_id"), "", "", flag(row, "is_root"),
                text(row, "conversation_id"), row.getLong("tool_call_count"), list(row, "tool_names"),
                flag(row, "flagged"), list(row, "flagged_terms"));
    }

    private static LegacyException exception(ResultSet row) throws SQLException {
        return new LegacyException(new ExceptionStackTrace(uuid(row, "id"), uuid(row, "project_id"), text(row, "trace_id"), "",
                text(row, "trace_type"), text(row, "exception_hash"), text(row, "stack_trace"), time(row, "recorded_at"),
                attributes(row), text(row, "app_version"), text(row, "server_name"), flag(row, "is_message"),
                uuid(row, "session_id")), text(row, "distributed_trace_id"));
    }

    private static LegacySpan span(ResultSet row) throws SQLException {
        return new LegacySpan(uuid(row, "project_id"), uuid(row, "id"), uuid(row, "trace_id"), text(row, "parent_span_id"),
                text(row, "name"), time(row, "start_time"), row.getLong("duration"), time(row, "recorded_at"), attributes(row));
    }

    private static boolean flag(ResultSet row, String column) throws SQLException {
        return row.getLong(column) != 0;
    }

    private static UUID uuid(ResultSet row, String column) throws SQLException {
        return Database.uuid(row.getObject(column));
    }

    private static Instant time(ResultSet row, String column) throws SQLException {
        return Database.storedInstant(row, column);
    }

    private static String text(ResultSet row, String column) throws SQLException {
        String value = row.getString(column);
        return value == null ? "" : value;
    }

    private static List<String> list(ResultSet row, String column) throws SQLException {
        String value = text(row, column);
        return value.isEmpty() ? List.of() : List.of(value.split(","));
    }

    private static Map<String, String> attributes(ResultSet row) throws SQLException {
        Map<String, String> attributes = Database.stringMap(row.getString("attributes"));
        return attributes == null ? Map.of() : attributes;
    }
}
