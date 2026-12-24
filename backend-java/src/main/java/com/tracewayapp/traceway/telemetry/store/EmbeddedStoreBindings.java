package com.tracewayapp.traceway.telemetry.store;

import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.telemetry.model.MetricPoint;
import dagger.Binds;
import dagger.Provides;
import jakarta.inject.Provider;

/** What ingest writes to the telemetry database next to a SQLite main database. */
@dagger.Module
public abstract class EmbeddedStoreBindings {
    private EmbeddedStoreBindings() {}

    @Provides
    static RowWriter rowWriter(Db db, Provider<EmbeddedInserts> inserts, Provider<DuckDbAppender> appender) {
        return isDuckDb(db) ? appender.get()::append : inserts.get()::insert;
    }

    @Provides
    static SpanRepository spans(Db db, RowWriter writer) {
        return isDuckDb(db)
                ? new EmbeddedSpanRepository(DuckDbTables.SPANS, writer, reason -> DroppedRows
                .report(DuckDbTables.SPANS.table(), reason))
                : new EmbeddedSpanRepository(EmbeddedSpanRepository.SPANS, writer, IngestCounters::spanRejected);
    }

    @Provides
    static MetricPointRepository metricPoints(Db db, RowWriter writer) {
        TableRows<MetricPoint> table = isDuckDb(db) ? DuckDbTables.METRIC_POINTS : EmbeddedTables.METRIC_POINTS;
        return points -> writer.write(table, points);
    }

    @Provides
    static EndpointRepository endpoints(RowWriter writer) {
        return rows -> writer.write(EmbeddedTables.ENDPOINTS, rows);
    }

    @Provides
    static TaskRepository tasks(RowWriter writer) {
        return rows -> writer.write(EmbeddedTables.TASKS, rows);
    }

    @Provides
    static AiTraceRepository aiTraces(RowWriter writer) {
        return rows -> writer.write(EmbeddedTables.AI_TRACES, rows);
    }

    @Provides
    static ExceptionRepository exceptions(RowWriter writer) {
        return rows -> writer.write(EmbeddedTables.EXCEPTIONS, rows);
    }

    @Provides
    static LogRecordRepository logRecords(RowWriter writer) {
        return rows -> writer.write(EmbeddedTables.LOG_RECORDS, rows);
    }

    /** A segment that is missing here leaves its file orphaned in storage, and the uploader counts failed batches. */
    @Provides
    static SessionRecordingRepository sessionRecordings(RowWriter writer) {
        return rows -> writer.writeAll(EmbeddedTables.SESSION_RECORDINGS, rows);
    }

    @Binds
    abstract MetricHistogramRepository metricHistograms(EmbeddedMetricHistogramRepository repository);

    @Binds
    abstract ProfileRepository profiles(EmbeddedProfileRepository repository);

    @Binds
    abstract SessionRepository sessions(EmbeddedSessionRepository repository);

    @Binds
    abstract SessionReasonRepository sessionReasons(EmbeddedSessionReasonRepository repository);

    private static boolean isDuckDb(Db db) {
        return db.storage() == Storage.DUCKDB;
    }
}
