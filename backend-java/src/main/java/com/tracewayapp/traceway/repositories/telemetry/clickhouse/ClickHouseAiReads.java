package com.tracewayapp.traceway.repositories.telemetry.clickhouse;

import com.tracewayapp.traceway.config.ClickHouseStorage;
import com.tracewayapp.traceway.db.clickhouse.ResultRows;
import com.tracewayapp.traceway.models.telemetry.AiConversationStats;
import com.tracewayapp.traceway.models.telemetry.AiConversationThresholds;
import com.tracewayapp.traceway.models.telemetry.AiTrace;
import com.tracewayapp.traceway.models.telemetry.AiTraceStats;
import com.tracewayapp.traceway.models.telemetry.AiTraceSummary;
import com.tracewayapp.traceway.models.telemetry.AiUserStats;
import com.tracewayapp.traceway.models.telemetry.Page;
import com.tracewayapp.traceway.models.telemetry.search.ConversationFilter;
import com.tracewayapp.traceway.models.telemetry.search.NameFilter;
import com.tracewayapp.traceway.models.telemetry.search.SortOrder;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import com.tracewayapp.traceway.repositories.telemetry.AiConversations;
import com.tracewayapp.traceway.repositories.telemetry.AiReads;
import com.tracewayapp.traceway.repositories.telemetry.Sql;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import org.springframework.stereotype.Repository;

@Repository
@ClickHouseStorage
public class ClickHouseAiReads implements AiReads {
    private static final String COLUMNS = "id, project_id, recorded_at, duration, status_code, model, response_model, provider,"
            + " operation, input_tokens, output_tokens, total_tokens, cached_tokens, reasoning_tokens, input_cost, output_cost,"
            + " total_cost, trace_name, user_id, finish_reason, server_name, app_version, storage_key, attributes, trace_id,"
            + " span_id, parent_span_id, is_root, conversation_id, tool_call_count, tool_names, flagged, flagged_terms";
    private static final Set<String> SORTABLE = Set.of("recorded_at", "duration", "total_tokens", "total_cost", "input_tokens",
            "output_tokens");
    private static final Set<String> GROUPS_SORTABLE = Set.of("count", "p50_duration", "p95_duration", "avg_duration",
            "total_tokens", "total_cost", "last_seen");
    private static final Set<String> CONVERSATIONS_SORTABLE = Set.of("turns", "total_cost", "total_tokens", "tool_call_count",
            "user_id", "first_seen", "last_seen");
    private static final Set<String> USERS_SORTABLE = Set.of("conversation_count", "total_calls", "avg_turns", "min_turns",
            "median_turns", "avg_conversation_cost", "total_cost", "flagged_conversation_count", "total_tokens", "last_seen");

    private final ClickHouseSql clickHouseSql;

    ClickHouseAiReads(ClickHouseSql clickHouseSql) {
        this.clickHouseSql = clickHouseSql;
    }

    private static AiTrace trace(ResultRows row) {
        return new AiTrace(row.uuid("id"), row.uuid("project_id"), row.time("recorded_at"), row.number("duration"),
                row.integer("status_code"), row.text("model"), row.text("response_model"), row.text("provider"),
                row.text("operation"), row.number("input_tokens"), row.number("output_tokens"), row.number("total_tokens"),
                row.number("cached_tokens"), row.number("reasoning_tokens"), row.decimal("input_cost"), row.decimal("output_cost"),
                row.decimal("total_cost"), row.text("trace_name"), row.text("user_id"), row.text("finish_reason"),
                row.text("server_name"), row.text("app_version"), row.text("storage_key"), row.map("attributes"),
                row.text("trace_id"), row.text("span_id"), row.text("parent_span_id"), row.flag("is_root"),
                row.text("conversation_id"), row.number("tool_call_count"), row.csv("tool_names"), row.flag("flagged"),
                row.csv("flagged_terms"));
    }

    private static Sql select(String columns, Sql where) {
        return Sql.of("SELECT " + columns + " FROM ai_traces_v2 WHERE ").add(where);
    }

    @Override
    public Page<AiTraceStats> grouped(Window window, NameFilter filter, Page.Request page, SortOrder order) {
        Sql where = Sql.within(window).add(ClickHouseConditions.named(filter, "", "trace_name"));
        long total = clickHouseSql.number(select("uniq(trace_name)", where));
        return new Page<>(clickHouseSql.listOrNull(select("""
                trace_name, count() AS count, quantile(0.5)(duration) AS p50_duration, quantile(0.95)(duration) AS p95_duration,
                avg(duration) AS avg_duration, sum(total_tokens) AS total_tokens, sum(total_cost) AS total_cost,
                avg(input_tokens) AS avg_input_tokens, avg(output_tokens) AS avg_output_tokens, max(recorded_at) AS last_seen,
                max(is_root) AS has_root, max(if(is_root = 0, 1, 0)) AS has_non_root""", where)
                .add(" GROUP BY trace_name ORDER BY " + order.column(GROUPS_SORTABLE, "total_cost") + " " + order.keyword()
                        + " LIMIT ? OFFSET ?", page.size(), page.offset()), row ->
                new AiTraceStats(row.text("trace_name"), row.number("count"), row.number("p50_duration"),
                        row.number("p95_duration"), row.number("avg_duration"), row.number("total_tokens"), row.decimal("total_cost"),
                        row.decimal("avg_input_tokens"), row.decimal("avg_output_tokens"), row.time("last_seen"),
                        row.flag("has_root"), row.flag("has_non_root"))), total);
    }

    @Override
    public Page<AiTrace> ofTraceName(Window window, String traceName, Page.Request page, SortOrder order) {
        Sql where = Sql.within(window).add(" AND trace_name = ?", traceName);
        long total = clickHouseSql.number(select("count()", where));
        return new Page<>(clickHouseSql.listOrNull(select(COLUMNS, where)
                .add(" ORDER BY " + order.column(SORTABLE, "recorded_at") + " " + order.keyword() + " LIMIT ? OFFSET ?",
                        page.size(), page.offset()), ClickHouseAiReads::trace), total);
    }

    @Override
    public AiTraceSummary stats(Window window, String traceName) {
        return clickHouseSql.first(select("""
                count() AS count, if(count() > 0, avg(duration) / 1000000, 0) AS avg_ms,
                if(count() > 0, quantile(0.5)(duration) / 1000000, 0) AS p50_ms,
                if(count() > 0, quantile(0.95)(duration) / 1000000, 0) AS p95_ms,
                sum(total_tokens) AS total_tokens, sum(total_cost) AS total_cost,
                if(count() > 0, avg(input_tokens), 0) AS avg_input_tokens,
                if(count() > 0, avg(output_tokens), 0) AS avg_output_tokens""",
                Sql.within(window).add(" AND trace_name = ?", traceName)), row ->
                new AiTraceSummary(row.number("count"), row.decimal("avg_ms"), row.decimal("p50_ms"), row.decimal("p95_ms"),
                        row.number("total_tokens"), row.decimal("total_cost"), row.decimal("avg_input_tokens"),
                        row.decimal("avg_output_tokens"), row.number("count") / window.minutes()));
    }

    @Override
    public Optional<AiTrace> find(UUID projectId, UUID id, Instant recordedAt) {
        Sql where = Sql.of("project_id = ? AND id = ?", projectId, id);
        if (recordedAt != null) {
            where.add(Sql.around(recordedAt, Window.TRACE));
        }
        return Optional.ofNullable(clickHouseSql.first(select(COLUMNS, where).add(" LIMIT 1"), ClickHouseAiReads::trace));
    }

    @Override
    public List<AiTrace> ofTrace(String traceId, List<UUID> projectIds, Instant recordedAt) {
        return clickHouseSql.list(select(COLUMNS, Sql.of("trace_id = ? AND project_id IN (?)", traceId, projectIds)
                .add(Sql.around(recordedAt, Window.DISTRIBUTED_TRACE))).add(" ORDER BY recorded_at ASC"), ClickHouseAiReads::trace);
    }

    private static Sql matchingCall(ConversationFilter filter) {
        String text = filter.search();
        return Sql.of("")
                .addIf(!text.isEmpty(), " AND (positionCaseInsensitive(conversation_id, ?) > 0"
                        + " OR positionCaseInsensitive(user_id, ?) > 0 OR positionCaseInsensitive(model, ?) > 0"
                        + " OR positionCaseInsensitive(tool_names, ?) > 0 OR positionCaseInsensitive(flagged_terms, ?) > 0)",
                        text, text, text, text, text)
                .addIf(!filter.userId().isEmpty(), " AND user_id = ?", filter.userId())
                .addIf(!filter.model().isEmpty(), " AND model = ?", filter.model())
                .addIf(!filter.toolName().isEmpty(), " AND position(concat(',', tool_names, ','), concat(',', ?, ',')) > 0",
                        filter.toolName());
    }

    /**
     * The columns of the outer {@code WHERE} name their table: the sums have the names of the columns they are made of, and
     * ClickHouse would take a bare name for the sum. For the same reason {@code HAVING} names the sum.
     */
    private static Sql conversationStats(Window window, ConversationFilter filter) {
        Sql where = Sql.of("ai_traces_v2.project_id = ? AND ai_traces_v2.recorded_at >= ? AND ai_traces_v2.recorded_at <= ?"
                + " AND ai_traces_v2.conversation_id != ''", window.projectId(), window.from(), window.to());
        Sql matching = matchingCall(filter);
        if (!matching.text().isEmpty()) {
            // A plain condition would drop the calls that do not match from the conversation's sums.
            where.add(" AND ai_traces_v2.conversation_id IN (")
                    .add(select("DISTINCT conversation_id", Sql.within(window).add(" AND conversation_id != ''"))).add(matching).add(")");
        }
        return select("""
                conversation_id, max(user_id) AS user_id, count() AS turns, sum(total_tokens) AS total_tokens,
                sum(total_cost) AS total_cost, sum(tool_call_count) AS tool_call_count,
                arrayStringConcat(groupUniqArray(tool_names), ',') AS tool_names,
                arrayStringConcat(groupUniqArray(model), ',') AS models, max(flagged) AS flagged,
                arrayStringConcat(groupUniqArray(flagged_terms), ',') AS flagged_terms, min(recorded_at) AS first_seen,
                max(recorded_at) AS last_seen""", where)
                .add(" GROUP BY conversation_id").addIf(filter.flaggedOnly(), " HAVING flagged = 1");
    }

    @Override
    public Conversations conversations(Window window, ConversationFilter filter, Page.Request page, SortOrder order) {
        Sql grouped = conversationStats(window, filter);
        long total = clickHouseSql.number(Sql.of("SELECT count() FROM (").add(grouped).add(")"));
        AiConversationThresholds thresholds = clickHouseSql.first(Sql.of("SELECT if(count() > 0, quantile(0.95)(total_cost), 0)"
                + " AS cost, if(count() > 0, quantile(0.95)(turns), 0) AS turns_p95 FROM (").add(grouped).add(")"),
                row -> new AiConversationThresholds(row.decimal("cost"), row.decimal("turns_p95")));
        List<AiConversationStats> stats = clickHouseSql.listOrNull(grouped.add(" ORDER BY "
                + order.column(CONVERSATIONS_SORTABLE, "last_seen") + " " + order.keyword() + " LIMIT ? OFFSET ?",
                page.size(), page.offset()), row ->
                new AiConversationStats(row.text("conversation_id"), row.text("user_id"), row.number("turns"),
                        row.number("total_tokens"), row.decimal("total_cost"), row.number("tool_call_count"),
                        union(row, "tool_names"), union(row, "models"), row.flag("flagged"), union(row, "flagged_terms"),
                        row.time("first_seen"), row.time("last_seen")));
        return new Conversations(new Page<>(stats, total), thresholds);
    }

    private static List<String> union(ResultRows row, String column) {
        return AiConversations.union(Stream.of(row.text(column)));
    }

    @Override
    public List<AiTrace> ofConversation(UUID projectId, String conversationId, Instant from, Instant to) {
        Sql where = Sql.of("project_id = ? AND conversation_id = ?", projectId, conversationId);
        if (from != null) {
            where.add(" AND recorded_at >= ?", from);
        }
        if (to != null) {
            where.add(" AND recorded_at <= ?", to);
        }
        return clickHouseSql.list(select(COLUMNS, where).add(" ORDER BY recorded_at ASC LIMIT 1000"), ClickHouseAiReads::trace);
    }

    @Override
    public Page<AiUserStats> users(Window window, String search, Page.Request page, SortOrder order) {
        Sql where = Sql.within(window).add(" AND user_id != '' AND conversation_id != ''")
                .addIf(!search.isEmpty(), " AND positionCaseInsensitive(user_id, ?) > 0", search);
        long total = clickHouseSql.number(select("uniq(user_id)", where));
        return new Page<>(clickHouseSql.listOrNull(Sql.of("""
                SELECT user_id, count() AS conversation_count, sum(turns) AS total_calls, avg(turns) AS avg_turns,
                    min(turns) AS min_turns, quantile(0.5)(turns) AS median_turns, avg(conv_cost) AS avg_conversation_cost,
                    sum(conv_cost) AS total_cost, sum(conv_flagged) AS flagged_conversation_count,
                    sum(conv_tokens) AS total_tokens, max(conv_last_seen) AS last_seen
                FROM (""").add(select("user_id, conversation_id, count() AS turns, sum(total_cost) AS conv_cost,"
                + " sum(total_tokens) AS conv_tokens, max(flagged) AS conv_flagged, max(recorded_at) AS conv_last_seen", where))
                .add(" GROUP BY user_id, conversation_id) GROUP BY user_id ORDER BY " + order.column(USERS_SORTABLE, "total_cost")
                        + " " + order.keyword() + " LIMIT ? OFFSET ?", page.size(), page.offset()), row ->
                new AiUserStats(row.text("user_id"), row.number("conversation_count"), row.number("total_calls"),
                        row.decimal("avg_turns"), row.number("min_turns"), row.decimal("median_turns"),
                        row.decimal("avg_conversation_cost"), row.decimal("total_cost"), row.number("flagged_conversation_count"),
                        row.number("total_tokens"), row.time("last_seen"))), total);
    }

    /** Null without any. */
    @Override
    public List<String> models(Window window) {
        return clickHouseSql.listOrNull(select("DISTINCT model", Sql.within(window).add(" AND model != ''"))
                .add(" ORDER BY model LIMIT 200"), row -> row.text("model"));
    }

    @Override
    public List<String> toolNames(Window window) {
        return AiConversations.union(clickHouseSql.list(select("DISTINCT tool_names", Sql.within(window)
                .add(" AND tool_names != ''")).add(" LIMIT 500"), row -> row.text("tool_names")).stream());
    }
}
