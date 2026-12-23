package com.tracewayapp.traceway.telemetry.read;

import com.tracewayapp.traceway.telemetry.model.SessionRecording;
import com.tracewayapp.traceway.telemetry.model.SessionRecordingReason;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

public final class SqliteSessionReads implements SessionReads {
    private static final long SPAN_MINUTES = SessionEnd.MAX_SPAN.toMinutes();
    private static final int REASONS_PER_PAGE = 2000;
    private static final int KNOWN_REASONS = 200;

    private static final String COLUMNS = "sessions.id, sessions.project_id, sessions.started_at, sessions.ended_at,"
            + " sessions.duration, sessions.client_ip, sessions.attributes, sessions.app_version, sessions.server_name,"
            + " sessions.trace_id";
    private static final String RECORDING_COLUMNS = "id, project_id, exception_id, session_id, segment_index, file_path,"
            + " recorded_at, ended_at";

    private static final String ACTIVITY = """
             LEFT JOIN (
                SELECT r.session_id,
                    MAX(COALESCE(r.ended_at, r.recorded_at)) AS last_activity,
                    MAX(CASE WHEN julianday(COALESCE(r.ended_at, r.recorded_at)) <= julianday(s.started_at) + %d / 1440.0
                        THEN COALESCE(r.ended_at, r.recorded_at) END) AS span_activity,
                    MAX(r.recorded_at) AS last_received
                FROM session_recordings AS r
                JOIN sessions AS s ON s.id = r.session_id AND s.project_id = r.project_id
                WHERE r.project_id = ? AND r.session_id IS NOT NULL AND r.recorded_at >= ? AND r.recorded_at <= ?
                GROUP BY r.session_id
            ) AS activity ON activity.session_id = sessions.id""".formatted(SPAN_MINUTES);

    /** {@link SessionEnd#resolve} in SQL, in milliseconds; {@code SessionReadsTest} holds the two together. */
    private static final String DURATION = """
            CASE WHEN activity.last_activity IS NULL THEN MIN(sessions.duration / 1000000, %1$d)
                ELSE MIN(CAST(ROUND((julianday(CASE
                    WHEN sessions.ended_at > MAX(%3$s, sessions.started_at)
                        AND julianday(sessions.ended_at) < julianday(MAX(%3$s, sessions.started_at)) + %2$d / 1440.0
                    THEN sessions.ended_at ELSE MAX(%3$s, sessions.started_at) END) - julianday(sessions.started_at)) * 86400000)
                    AS INTEGER), %1$d) END""".formatted(SessionEnd.MAX_SPAN.toMillis(), SessionEnd.IDLE.toMinutes(), """
            (CASE WHEN julianday(activity.last_activity) > julianday(sessions.started_at) + %d / 1440.0
                THEN COALESCE(activity.span_activity, sessions.started_at) ELSE activity.last_activity END)""".formatted(SPAN_MINUTES));

    private static Session session(Row row) throws SQLException {
        return new Session(null, row.uuid("id"), row.uuid("project_id"), row.time("started_at"), row.time("ended_at"),
                row.number("duration"), row.text("client_ip"), row.map("attributes"), row.text("app_version"),
                row.text("server_name"), row.text("trace_id"), false, null);
    }

    private static SessionEnd.Activity activity(Row row) throws SQLException {
        return new SessionEnd.Activity(row.time("last_activity"), row.time("span_activity"), row.time("last_received"));
    }

    private static SessionRecording recording(Row row) throws SQLException {
        return new SessionRecording(row.uuid("id"), row.uuid("project_id"), row.uuid("exception_id"), row.uuid("session_id"),
                row.integer("segment_index"), row.text("file_path"), row.time("recorded_at"), row.time("ended_at"));
    }

    private static Sql where(Window window, String search, List<AttributeFilter> filters) {
        Sql where = Sql.of("sessions.project_id = ? AND sessions.started_at >= ? AND sessions.started_at <= ?",
                window.projectId(), window.from(), window.to());
        String text = search.strip();
        where.addIf(!text.isEmpty(), " AND (instr(lower(CAST(sessions.id AS TEXT)), lower(?)) > 0"
                + " OR instr(lower(client_ip), lower(?)) > 0 OR EXISTS (SELECT 1 FROM json_each(sessions.attributes) AS attr"
                + " WHERE instr(lower(attr.value), lower(?)) > 0))", text, text, text);
        for (AttributeFilter filter : filters) {
            if (filter.key().equals(RECORDING_TRIGGER)) {
                where.add(" AND sessions.id IN (SELECT session_id FROM session_recording_reasons WHERE project_id = ?"
                        + " AND trigger_id IN ", window.projectId()).addIn(List.of(filter.value().split(",", -1))).add(")");
            } else if (!filter.key().isEmpty()) {
                where.add(" AND ").add(filter.condition("sessions"));
            }
        }
        return where;
    }

    @Override
    public Page<Session> list(Window window, String search, List<AttributeFilter> filters, Page.Request page, SortOrder order) {
        Sql where = where(window, search, filters);
        long total = Sql.of("SELECT COUNT(*) FROM sessions WHERE ").add(where).number();
        Instant now = Instant.now();
        return new Page<>(Sql.of("SELECT " + COLUMNS + ", activity.last_activity, activity.span_activity, activity.last_received"
                + " FROM sessions" + ACTIVITY, window.projectId(), window.from().minus(Window.TRACE), window.to().plus(Window.TRACE))
                .add(" WHERE ").add(where)
                .add(" ORDER BY " + ("duration".equals(order.by()) ? DURATION : "sessions.started_at") + " " + order.keyword()
                        + " LIMIT ? OFFSET ?", page.size(), page.offset())
                .list(row -> SessionEnd.resolve(session(row), activity(row), now)), total);
    }

    @Override
    public Optional<Session> find(UUID projectId, UUID id, Instant startedAt) {
        Session session = Sql.of("SELECT " + COLUMNS + " FROM sessions WHERE project_id = ? AND id = ?", projectId, id)
                .addIf(startedAt != null, " AND started_at >= ? AND started_at <= ?",
                        startedAt == null ? null : startedAt.minus(Window.TRACE), startedAt == null ? null : startedAt.plus(Window.TRACE))
                .add(" LIMIT 1").first(SqliteSessionReads::session);
        if (session == null) {
            return Optional.empty();
        }
        SessionEnd.Activity activity = Sql.of("SELECT MAX(COALESCE(ended_at, recorded_at)) AS last_activity,"
                + " MAX(CASE WHEN julianday(COALESCE(ended_at, recorded_at)) <= julianday(?) THEN COALESCE(ended_at, recorded_at) END)"
                + " AS span_activity, MAX(recorded_at) AS last_received FROM session_recordings"
                + " WHERE project_id = ? AND session_id = ?", session.startedAt().plus(SessionEnd.MAX_SPAN), projectId, id)
                .add(Window.around(session.startedAt(), Window.TRACE)).first(SqliteSessionReads::activity);
        return Optional.of(SessionEnd.resolve(session, activity, Instant.now()));
    }

    @Override
    public List<SessionRecording> recordingOfException(UUID projectId, UUID exceptionId) {
        return ExceptionRecording.segments(Sql.of("SELECT " + RECORDING_COLUMNS + " FROM session_recordings WHERE project_id = ?"
                + " AND exception_id = ? ORDER BY recorded_at DESC LIMIT ?", projectId, exceptionId, ExceptionRecording.ROW_LIMIT)
                .list(SqliteSessionReads::recording));
    }

    @Override
    public List<SessionRecording> recordingOfSession(UUID projectId, UUID sessionId, Instant startedAt) {
        return Sql.of("SELECT " + RECORDING_COLUMNS + " FROM session_recordings WHERE project_id = ? AND session_id = ?", projectId,
                sessionId).add(Window.around(startedAt, Window.TRACE)).add(" ORDER BY segment_index ASC, recorded_at ASC")
                .list(SqliteSessionReads::recording);
    }

    @Override
    public Map<UUID, List<SessionRecordingReason>> reasons(UUID projectId, Collection<UUID> sessionIds) {
        Map<UUID, List<SessionRecordingReason>> reasons = new HashMap<>();
        if (sessionIds.isEmpty()) {
            return reasons;
        }
        return Sql.of("SELECT session_id, trigger_id, revision, MIN(name) AS name, MIN(sequence) AS sequence, MIN(fired_at) AS fired"
                + " FROM session_recording_reasons WHERE project_id = ? AND session_id IN ", projectId).addIn(sessionIds)
                .add(" GROUP BY session_id, trigger_id, revision ORDER BY MIN(fired_at) LIMIT " + REASONS_PER_PAGE).read(rows -> {
                    Row row = new Row(rows);
                    while (rows.next()) {
                        reasons.computeIfAbsent(row.uuid("session_id"), id -> new ArrayList<>()).add(reason(row));
                    }
                    return reasons;
                });
    }

    @Override
    public List<SessionRecordingReason> reasons(UUID projectId) {
        return Sql.of("SELECT trigger_id, name, sequence, revision, MAX(fired_at) AS fired FROM session_recording_reasons"
                + " WHERE project_id = ? GROUP BY trigger_id, name, sequence, revision ORDER BY MAX(fired_at) DESC LIMIT "
                + KNOWN_REASONS, projectId).list(SqliteSessionReads::reason);
    }

    private static SessionRecordingReason reason(Row row) throws SQLException {
        return new SessionRecordingReason(row.text("trigger_id"), row.text("name"), row.text("sequence"), row.text("revision"),
                Instant.ofEpochMilli(row.number("fired")));
    }
}
