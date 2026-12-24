package com.tracewayapp.traceway.telemetry.store;

import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.db.Repositories;

/** Registers what ingest writes to the telemetry database next to a SQLite main database. */
public final class EmbeddedRepositories {
    private static final String UPSERT_SESSION = """
            INSERT INTO sessions (id, project_id, started_at, ended_at, duration, client_ip, attributes, app_version, server_name, trace_id)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(id) DO UPDATE SET
              ended_at = COALESCE(excluded.ended_at, sessions.ended_at),
              duration = CASE WHEN excluded.duration > 0 THEN excluded.duration ELSE sessions.duration END,
              attributes = excluded.attributes,
              app_version = excluded.app_version,
              server_name = excluded.server_name,
              trace_id = excluded.trace_id
            WHERE sessions.project_id = excluded.project_id""";
    private static final String UPSERT_REASON = """
            INSERT INTO session_recording_reasons (project_id, session_id, trigger_id, revision, name, sequence, fired_at)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (project_id, trigger_id, session_id, revision) DO UPDATE
            SET fired_at = CASE WHEN excluded.fired_at < session_recording_reasons.fired_at THEN excluded.fired_at
                ELSE session_recording_reasons.fired_at END""";

    private EmbeddedRepositories() {}

    public static void register(Storage storage) {
        switch (storage) {
            case SQLITE -> {
                register(EmbeddedInserts::insert);
                Repositories.register(MetricPointRepository.class,
                        points -> EmbeddedInserts.insert(EmbeddedTables.METRIC_POINTS, points));
                Repositories.register(SpanRepository.class, new EmbeddedSpanRepository(EmbeddedSpanRepository.SPANS,
                        EmbeddedInserts::insert, IngestCounters::spanRejected));
            }
            case DUCKDB -> {
                register(DuckDbAppender::append);
                Repositories.register(MetricPointRepository.class, points -> DuckDbAppender.append(DuckDbTables.METRIC_POINTS, points));
                Repositories.register(SpanRepository.class, new EmbeddedSpanRepository(DuckDbTables.SPANS, DuckDbAppender::append,
                        reason -> DroppedRows.report(DuckDbTables.SPANS.table(), reason)));
            }
            case PGCH -> throw new IllegalArgumentException("ClickHouse is not an embedded store");
        }
    }

    private static void register(RowWriter writer) {
        Repositories.register(EndpointRepository.class, rows -> writer.write(EmbeddedTables.ENDPOINTS, rows));
        Repositories.register(TaskRepository.class, rows -> writer.write(EmbeddedTables.TASKS, rows));
        Repositories.register(AiTraceRepository.class, rows -> writer.write(EmbeddedTables.AI_TRACES, rows));
        Repositories.register(ExceptionRepository.class, rows -> writer.write(EmbeddedTables.EXCEPTIONS, rows));
        Repositories.register(LogRecordRepository.class, rows -> writer.write(EmbeddedTables.LOG_RECORDS, rows));
        // A segment that is missing here leaves its file orphaned in storage, and the uploader counts failed batches.
        Repositories.register(SessionRecordingRepository.class, rows -> writer.writeAll(EmbeddedTables.SESSION_RECORDINGS, rows));
        Repositories.register(MetricHistogramRepository.class, new EmbeddedMetricHistogramRepository(writer));
        Repositories.register(ProfileRepository.class, new EmbeddedProfileRepository(writer));
        Repositories.register(SessionRepository.class, sessions -> EmbeddedInserts.run(UPSERT_SESSION, sessions, s -> new Object[] {
            s.id(), s.projectId(), s.startedAt(), s.endedAt(), s.duration(), s.clientIP(), EmbeddedTables.json(s.attributes()),
            s.appVersion(), s.serverName(), s.traceId()}));
        Repositories.register(SessionReasonRepository.class, reasons -> EmbeddedInserts.run(UPSERT_REASON, reasons, r -> new Object[] {
            r.projectId(), r.sessionId(), r.triggerId(), r.revision(), r.name(), r.sequence(), r.firedAt().toEpochMilli()}));
    }
}
