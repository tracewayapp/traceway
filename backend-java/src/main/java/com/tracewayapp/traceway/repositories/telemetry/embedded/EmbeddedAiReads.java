package com.tracewayapp.traceway.repositories.telemetry.embedded;

import com.tracewayapp.traceway.config.EmbeddedStorage;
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
import com.tracewayapp.traceway.query.text.UnstableSort;
import com.tracewayapp.traceway.repositories.telemetry.AiConversations;
import com.tracewayapp.traceway.repositories.telemetry.AiReads;
import com.tracewayapp.traceway.repositories.telemetry.Ordering;
import com.tracewayapp.traceway.repositories.telemetry.Row;
import com.tracewayapp.traceway.repositories.telemetry.Sql;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import org.springframework.stereotype.Repository;

@Repository
@EmbeddedStorage
public class EmbeddedAiReads implements AiReads {
    private static final String COLUMNS = "id, project_id, recorded_at, duration, status_code, model, response_model, provider,"
            + " operation, input_tokens, output_tokens, total_tokens, cached_tokens, reasoning_tokens, input_cost, output_cost,"
            + " total_cost, trace_name, user_id, finish_reason, server_name, app_version, storage_key, attributes, trace_id,"
            + " span_id, parent_span_id, is_root, conversation_id, tool_call_count, tool_names, flagged, flagged_terms";
    private static final Set<String> SORTABLE = Set.of("recorded_at", "duration", "total_tokens", "total_cost", "input_tokens",
            "output_tokens");

    private final EmbeddedSql embeddedSql;
    private final EmbeddedDialect dialect;

    public EmbeddedAiReads(EmbeddedSql embeddedSql, EmbeddedDialect dialect) {
        this.embeddedSql = embeddedSql;
        this.dialect = dialect;
    }

    private static AiTrace trace(Row row) throws SQLException {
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
        Sql where = Sql.within(window).add(Conditions.name(filter, "", "trace_name"));
        Map<String, double[]> percentiles = dialect.percentilesByName(select("trace_name AS name, duration", where), 0.5, 0.95);
        List<AiTraceStats> stats = embeddedSql.list(select("""
                trace_name, COUNT(*) AS count, AVG(duration) AS avg_duration, SUM(total_tokens) AS total_tokens,
                SUM(total_cost) AS total_cost, AVG(input_tokens) AS avg_input_tokens, AVG(output_tokens) AS avg_output_tokens,
                MAX(recorded_at) AS last_seen, MAX(is_root) AS has_root,
                MAX(CASE WHEN is_root = 0 THEN 1 ELSE 0 END) AS has_non_root""", where).add(" GROUP BY trace_name"), row -> {
                    double[] own = percentiles.getOrDefault(row.text("trace_name"), new double[2]);
                    return new AiTraceStats(row.text("trace_name"), row.number("count"), (long) own[0],
                            (long) own[1], (long) row.decimal("avg_duration"), row.number("total_tokens"),
                            row.decimal("total_cost"), row.decimal("avg_input_tokens"), row.decimal("avg_output_tokens"),
                            row.time("last_seen"), row.flag("has_root"), row.flag("has_non_root"));
                });
        long total = stats.size();
        Comparator<AiTraceStats> comparator = switch (order.by()) {
            case "count" -> Comparator.comparingLong(AiTraceStats::count);
            case "p50_duration" -> Comparator.comparingLong(AiTraceStats::p50Duration);
            case "p95_duration" -> Comparator.comparingLong(AiTraceStats::p95Duration);
            case "avg_duration" -> Comparator.comparingLong(AiTraceStats::avgDuration);
            case "total_tokens" -> Comparator.comparingLong(AiTraceStats::totalTokens);
            case "last_seen" -> Comparator.comparing(AiTraceStats::lastSeen);
            default -> Comparator.comparingDouble(AiTraceStats::totalCost);
        };
        // Ascending is "not larger" on the Go server, which also decides how ties are ordered.
        UnstableSort.sort(stats, (a, b) -> order.ascending() ? comparator.compare(a, b) <= 0 : comparator.compare(a, b) > 0);
        return new Page<>(stats.isEmpty() ? null : Ordering.page(stats, page), total);
    }

    @Override
    public Page<AiTrace> ofTraceName(Window window, String traceName, Page.Request page, SortOrder order) {
        Sql where = Sql.within(window).add(" AND trace_name = ?", traceName);
        long total = embeddedSql.number(select("COUNT(*)", where));
        return new Page<>(embeddedSql.list(select(COLUMNS, where)
                .add(" ORDER BY " + order.column(SORTABLE, "recorded_at") + " " + order.keyword() + " LIMIT ? OFFSET ?",
                        page.size(), page.offset()), EmbeddedAiReads::trace), total);
    }

    @Override
    public AiTraceSummary stats(Window window, String traceName) {
        Sql where = Sql.within(window).add(" AND trace_name = ?", traceName);
        double[] percentiles = dialect.percentiles(select("CAST(duration AS DOUBLE) / 1000000.0 AS duration", where), 0.5, 0.95);
        return embeddedSql.first(select("""
                COUNT(*) AS count, COALESCE(AVG(duration) / 1000000.0, 0) AS avg_ms, COALESCE(SUM(total_tokens), 0) AS total_tokens,
                COALESCE(SUM(total_cost), 0) AS total_cost, COALESCE(AVG(input_tokens), 0) AS avg_input_tokens,
                COALESCE(AVG(output_tokens), 0) AS avg_output_tokens""", where),
                row -> new AiTraceSummary(row.number("count"), row.decimal("avg_ms"), percentiles[0], percentiles[1],
                        row.number("total_tokens"), row.decimal("total_cost"), row.decimal("avg_input_tokens"),
                        row.decimal("avg_output_tokens"), row.number("count") / window.minutes()));
    }

    @Override
    public Optional<AiTrace> find(UUID projectId, UUID id, Instant recordedAt) {
        Sql where = Sql.of("project_id = ? AND id = ?", projectId, id);
        if (recordedAt != null) {
            where.add(Sql.around(recordedAt, Window.TRACE));
        }
        return Optional.ofNullable(embeddedSql.first(select(COLUMNS, where).add(" LIMIT 1"), EmbeddedAiReads::trace));
    }

    @Override
    public List<AiTrace> ofTrace(String traceId, List<UUID> projectIds, Instant recordedAt) {
        return embeddedSql.list(select(COLUMNS, Sql.of("trace_id = ? AND project_id IN ", traceId).addIn(projectIds)
                .add(Sql.around(recordedAt, Window.DISTRIBUTED_TRACE))).add(" ORDER BY recorded_at ASC"),
                EmbeddedAiReads::trace);
    }

    private static Sql matchingCall(ConversationFilter filter) {
        String text = filter.search();
        return Sql.of("")
                .addIf(!text.isEmpty(), " AND (INSTR(LOWER(conversation_id), LOWER(?)) > 0 OR INSTR(LOWER(user_id), LOWER(?)) > 0"
                        + " OR INSTR(LOWER(model), LOWER(?)) > 0 OR INSTR(LOWER(tool_names), LOWER(?)) > 0"
                        + " OR INSTR(LOWER(flagged_terms), LOWER(?)) > 0)", text, text, text, text, text)
                .addIf(!filter.userId().isEmpty(), " AND user_id = ?", filter.userId())
                .addIf(!filter.model().isEmpty(), " AND model = ?", filter.model())
                .addIf(!filter.toolName().isEmpty(), " AND INSTR(',' || tool_names || ',', ',' || ? || ',') > 0", filter.toolName());
    }

    @Override
    public Conversations conversations(Window window, ConversationFilter filter, Page.Request page, SortOrder order) {
        Sql inConversations = Sql.within(window).add(" AND conversation_id != ''");
        Sql where = Sql.of("").add(inConversations);
        Sql matching = matchingCall(filter);
        if (!matching.text().isEmpty()) {
            // A plain condition would drop the calls that do not match from the conversation's sums.
            where.add(" AND conversation_id IN (").add(select("DISTINCT conversation_id", inConversations)).add(matching).add(")");
        }
        List<AiConversationStats> stats = embeddedSql.list(select("""
                conversation_id, MAX(user_id) AS user_id, COUNT(*) AS turns, SUM(total_tokens) AS total_tokens,
                SUM(total_cost) AS total_cost, SUM(tool_call_count) AS tool_call_count,
                GROUP_CONCAT(DISTINCT tool_names) AS tool_names, GROUP_CONCAT(DISTINCT model) AS models, MAX(flagged) AS flagged,
                GROUP_CONCAT(DISTINCT flagged_terms) AS flagged_terms, MIN(recorded_at) AS first_seen,
                MAX(recorded_at) AS last_seen""", where)
                .add(" GROUP BY conversation_id").addIf(filter.flaggedOnly(), " HAVING MAX(flagged) = 1"),
                row -> new AiConversationStats(row.text("conversation_id"), row.text("user_id"), row.number("turns"),
                        row.number("total_tokens"), row.decimal("total_cost"), row.number("tool_call_count"),
                        union(row, "tool_names"), union(row, "models"), row.flag("flagged"), union(row, "flagged_terms"),
                        row.time("first_seen"), row.time("last_seen")));
        long total = stats.size();
        AiConversationThresholds thresholds = AiConversations.thresholds(stats);
        return new Conversations(new Page<>(AiConversations.page(stats, order, page), total), thresholds);
    }

    private static List<String> union(Row row, String column) throws SQLException {
        return AiConversations.union(Stream.ofNullable(row.text(column)));
    }

    @Override
    public List<AiTrace> ofConversation(UUID projectId, String conversationId, Instant from, Instant to) {
        return embeddedSql.list(select(COLUMNS, Sql.of("project_id = ? AND conversation_id = ?", projectId, conversationId)
                .addIf(from != null, " AND recorded_at >= ?", from).addIf(to != null, " AND recorded_at <= ?", to))
                .add(" ORDER BY recorded_at ASC LIMIT 1000"), EmbeddedAiReads::trace);
    }

    @Override
    public Page<AiUserStats> users(Window window, String search, Page.Request page, SortOrder order) {
        List<AiUserStats> stats = AiConversations.perUser(embeddedSql.list(select("""
                user_id, COUNT(*) AS turns, SUM(total_cost) AS cost, SUM(total_tokens) AS tokens, MAX(flagged) AS flagged,
                MAX(recorded_at) AS last_seen""", Sql.within(window).add(" AND user_id != '' AND conversation_id != ''")
                .addIf(!search.isEmpty(), " AND INSTR(LOWER(user_id), LOWER(?)) > 0", search))
                .add(" GROUP BY user_id, conversation_id"), row -> new AiConversations.UserConversation(row.text("user_id"), row
                .number("turns"), row.decimal("cost"),
                        row.number("tokens"), row.flag("flagged"), row.time("last_seen"))));
        long total = stats.size();
        return new Page<>(AiConversations.pageUsers(stats, order, page), total);
    }

    @Override
    public List<String> models(Window window) {
        return embeddedSql.list(select("DISTINCT model", Sql.within(window).add(" AND model != ''"))
                .add(" ORDER BY model LIMIT 200"), row -> row.text("model"));
    }

    @Override
    public List<String> toolNames(Window window) {
        return AiConversations.union(embeddedSql.list(select("DISTINCT tool_names", Sql.within(window).add(" AND tool_names != ''"))
                .add(" LIMIT 500"), row -> row.text("tool_names")).stream());
    }
}
