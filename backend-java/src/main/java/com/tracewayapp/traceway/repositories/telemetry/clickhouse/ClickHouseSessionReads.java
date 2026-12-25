package com.tracewayapp.traceway.repositories.telemetry.clickhouse;

import com.tracewayapp.traceway.config.ClickHouseStorage;
import com.tracewayapp.traceway.db.clickhouse.ResultRows;
import com.tracewayapp.traceway.models.telemetry.Page;
import com.tracewayapp.traceway.models.telemetry.RecordingReason;
import com.tracewayapp.traceway.models.telemetry.Session;
import com.tracewayapp.traceway.models.telemetry.SessionRecording;
import com.tracewayapp.traceway.models.telemetry.search.AttributeFilter;
import com.tracewayapp.traceway.models.telemetry.search.FilterSuggestion;
import com.tracewayapp.traceway.models.telemetry.search.SortOrder;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import com.tracewayapp.traceway.repositories.telemetry.ExceptionRecording;
import com.tracewayapp.traceway.repositories.telemetry.SessionEnd;
import com.tracewayapp.traceway.repositories.telemetry.SessionReads;
import com.tracewayapp.traceway.repositories.telemetry.Sql;
import com.tracewayapp.traceway.repositories.telemetry.SuggestionSource;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Repository;

/** A session is stored again with every update, so the table is read {@code FINAL}. */
@Repository
@ClickHouseStorage
public class ClickHouseSessionReads implements SessionReads {
    private static final long SPAN_MINUTES = SessionEnd.MAX_SPAN.toMinutes();
    private static final int REASONS_PER_PAGE = 2000;
    private static final int KNOWN_REASONS = 200;

    private static final String COLUMNS = "id, project_id, started_at, ended_at, duration, client_ip, attributes, app_version,"
            + " server_name, trace_id";
    private static final String RECORDING_COLUMNS = "id, project_id, exception_id, session_id, segment_index, file_path,"
            + " recorded_at, ended_at";
    private static final String IN_RANGE = "project_id = ? AND started_at >= ? AND started_at <= ?";

    private static final String ACTIVITY = """
            SELECT assumeNotNull(r.session_id) AS sid,
                max(coalesce(r.ended_at, toDateTime64(r.recorded_at, 3))) AS last_activity,
                maxIfOrNull(coalesce(r.ended_at, toDateTime64(r.recorded_at, 3)), coalesce(r.ended_at, toDateTime64(r.recorded_at, 3))
                    <= toDateTime64(ss.started_at, 3) + INTERVAL %d MINUTE) AS span_activity,
                max(r.recorded_at) AS last_received
            FROM session_recordings AS r
            INNER JOIN (SELECT id, started_at FROM sessions FINAL WHERE %s) AS ss ON ss.id = assumeNotNull(r.session_id)
            WHERE r.project_id = ? AND r.session_id IS NOT NULL AND r.recorded_at >= ? AND r.recorded_at <= ?
            GROUP BY sid""".formatted(SPAN_MINUTES, IN_RANGE);

    private static final String START = "toDateTime64(s.started_at, 3)";
    private static final String LAST = "greatest(if(assumeNotNull(a.last_activity) > " + START + " + INTERVAL " + SPAN_MINUTES
            + " MINUTE, assumeNotNull(coalesce(a.span_activity, " + START + ")), assumeNotNull(a.last_activity)), " + START + ")";

    /** {@link SessionEnd#resolve} in SQL, in milliseconds. */
    private static final String DURATION = """
            if(a.last_activity IS NULL, least(intDiv(s.duration, 1000000), %1$d),
                least(toInt64(dateDiff('millisecond', %3$s, if(
                    s.ended_at > %4$s AND s.ended_at < %4$s + INTERVAL %2$d MINUTE,
                    toDateTime64(assumeNotNull(s.ended_at), 3), %4$s))), %1$d))""".formatted(SessionEnd.MAX_SPAN.toMillis(),
            SessionEnd.IDLE.toMinutes(), START, LAST);

    private final ClickHouseSql clickHouseSql;
    private final ClickHouseSuggestions clickHouseSuggestions;

    ClickHouseSessionReads(ClickHouseSql clickHouseSql, ClickHouseSuggestions clickHouseSuggestions) {
        this.clickHouseSql = clickHouseSql;
        this.clickHouseSuggestions = clickHouseSuggestions;
    }

    private static Session session(ResultRows row) {
        return new Session(null, row.uuid("id"), row.uuid("project_id"), row.time("started_at"), row.time("ended_at"),
                row.number("duration"), row.text("client_ip"), row.map("attributes"), row.text("app_version"),
                row.text("server_name"), row.text("trace_id"), false, null);
    }

    private static SessionEnd.Activity activity(ResultRows row) {
        return new SessionEnd.Activity(row.time("last_activity"), row.time("span_activity"), row.time("last_received"));
    }

    private static SessionRecording recording(ResultRows row) {
        return new SessionRecording(row.uuid("id"), row.uuid("project_id"), row.uuid("exception_id"), row.uuid("session_id"),
                row.integer("segment_index"), row.text("file_path"), row.time("recorded_at"), row.time("ended_at"));
    }

    private static Sql inRange(Window window) {
        return Sql.of(IN_RANGE, window.projectId(), window.from(), window.to());
    }

    private static Sql matching(Window window, String search, List<AttributeFilter> filters) {
        String text = search.strip();
        Sql where = inRange(window).addIf(!text.isEmpty(), " AND (positionCaseInsensitiveUTF8(toString(id), ?) > 0"
                + " OR positionCaseInsensitiveUTF8(client_ip, ?) > 0 OR " + ClickHouseConditions.anyValueContains("attributes") + ")",
                text, text, text);
        for (AttributeFilter filter : filters) {
            if (filter.key().equals(RECORDING_TRIGGER)) {
                where.add(" AND (project_id, id) IN (SELECT project_id, session_id FROM session_recording_reasons"
                        + " WHERE trigger_id IN (?))", List.of(filter.value().split(",", -1)));
            } else {
                where.add(ClickHouseConditions.matching(List.of(filter), "attributes"));
            }
        }
        return where;
    }

    @Override
    public Page<Session> list(Window window, String search, List<AttributeFilter> filters, Page.Request page, SortOrder order) {
        Sql where = matching(window, search, filters);
        long total = clickHouseSql.number(Sql.of("SELECT count() FROM sessions FINAL WHERE ").add(where));
        Instant now = Instant.now();
        return new Page<>(clickHouseSql.listOrNull(Sql.of("""
                SELECT s.id AS id, s.project_id AS project_id, s.started_at AS started_at, s.ended_at AS ended_at,
                    s.duration AS duration, s.client_ip AS client_ip, s.attributes AS attributes, s.app_version AS app_version,
                    s.server_name AS server_name, s.trace_id AS trace_id, a.last_activity AS last_activity,
                    a.span_activity AS span_activity, a.last_received AS last_received
                FROM (SELECT\s""" + COLUMNS + " FROM sessions FINAL WHERE ").add(where).add(") AS s LEFT JOIN (" + ACTIVITY,
                        window.projectId(), window.from(), window.to(), window.projectId(), window.from().minus(Window.TRACE),
                        window.to().plus(Window.TRACE))
                .add(") AS a ON a.sid = s.id ORDER BY " + ("duration".equals(order.by()) ? DURATION : "s.started_at") + " "
                        + order.keyword() + " LIMIT ? OFFSET ? SETTINGS join_use_nulls = 1", page.size(), page.offset()),
                row -> SessionEnd.resolve(session(row), activity(row), now)), total);
    }

    @Override
    public List<String> suggest(Window window, String search, List<AttributeFilter> filters, FilterSuggestion wanted) {
        return clickHouseSuggestions.read(wanted, SuggestionSource.ofAttributes("attributes"),
                Sql.of("sessions FINAL WHERE ").add(matching(window, search, filters)));
    }

    @Override
    public Optional<Session> find(UUID projectId, UUID id, Instant startedAt) {
        Session session = clickHouseSql.first(Sql.of("SELECT " + COLUMNS + " FROM sessions FINAL WHERE project_id = ? AND id = ?",
                projectId, id).addIf(startedAt != null, " AND started_at >= ? AND started_at <= ?",
                startedAt == null ? null : startedAt.minus(Window.TRACE), startedAt == null ? null : startedAt.plus(Window.TRACE))
                .add(" LIMIT 1"), ClickHouseSessionReads::session);
        if (session == null) {
            return Optional.empty();
        }
        // The greatest time of no segments is the epoch, not NULL, so the segments are counted.
        SessionEnd.Activity activity = clickHouseSql.first(Sql.of("""
                SELECT count() AS segments, max(coalesce(ended_at, toDateTime64(recorded_at, 3))) AS last_activity,
                    maxIfOrNull(coalesce(ended_at, toDateTime64(recorded_at, 3)),
                        coalesce(ended_at, toDateTime64(recorded_at, 3)) <= ?) AS span_activity,
                    max(recorded_at) AS last_received
                FROM session_recordings WHERE project_id = ? AND session_id = ?""",
                session.startedAt().plus(SessionEnd.MAX_SPAN), projectId, id).add(Sql.around(session.startedAt(), Window.TRACE)),
                row -> row.number("segments") > 0 ? activity(row) : new SessionEnd.Activity(null, null, null));
        return Optional.of(SessionEnd.resolve(session, activity, Instant.now()));
    }

    @Override
    public List<SessionRecording> recordingOfException(UUID projectId, UUID exceptionId) {
        return ExceptionRecording.segments(clickHouseSql.list(Sql.of("SELECT " + RECORDING_COLUMNS + " FROM session_recordings"
                + " WHERE project_id = ? AND exception_id = ? ORDER BY recorded_at DESC LIMIT ?", projectId, exceptionId,
                ExceptionRecording.ROW_LIMIT), ClickHouseSessionReads::recording));
    }

    @Override
    public List<SessionRecording> recordingOfSession(UUID projectId, UUID sessionId, Instant startedAt) {
        return clickHouseSql.list(Sql.of("SELECT " + RECORDING_COLUMNS + " FROM session_recordings WHERE project_id = ?"
                + " AND session_id = ?", projectId, sessionId).add(Sql.around(startedAt, Window.TRACE))
                .add(" ORDER BY segment_index ASC, recorded_at ASC"), ClickHouseSessionReads::recording);
    }

    @Override
    public Map<UUID, List<RecordingReason>> reasons(UUID projectId, Collection<UUID> sessionIds) {
        Map<UUID, List<RecordingReason>> reasons = new HashMap<>();
        if (sessionIds.isEmpty()) {
            return reasons;
        }
        return clickHouseSql.read(Sql.of("""
                SELECT session_id, trigger_id, revision, min(name) AS first_name, min(sequence) AS first_sequence,
                    min(fired_at) AS fired
                FROM session_recording_reasons WHERE project_id = ? AND session_id IN (?)
                GROUP BY session_id, trigger_id, revision ORDER BY fired LIMIT\s""" + REASONS_PER_PAGE, projectId, sessionIds),
                rows -> {
                    while (rows.next()) {
                        reasons.computeIfAbsent(rows.uuid("session_id"), id -> new ArrayList<>())
                                .add(reason(rows, "first_name", "first_sequence"));
                    }
                    return reasons;
                });
    }

    @Override
    public List<RecordingReason> reasons(UUID projectId) {
        return clickHouseSql.list(Sql.of("SELECT trigger_id, name, sequence, revision, max(fired_at) AS fired"
                + " FROM session_recording_reasons WHERE project_id = ? GROUP BY trigger_id, name, sequence, revision"
                + " ORDER BY fired DESC LIMIT " + KNOWN_REASONS, projectId), row -> reason(row, "name", "sequence"));
    }

    private static RecordingReason reason(ResultRows row, String name, String sequence) {
        return new RecordingReason(row.text("trigger_id"), row.text(name), row.text(sequence), row.text("revision"),
                Instant.ofEpochMilli(row.number("fired")));
    }
}
