package com.tracewayapp.traceway.slo;

import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.telemetry.read.Row;
import com.tracewayapp.traceway.telemetry.read.SliBucket;
import com.tracewayapp.traceway.telemetry.read.Sql;
import com.tracewayapp.traceway.telemetry.read.SqliteSliReads;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.jdbi.v3.core.statement.PreparedBatch;

final class SqliteSloBucketRepository implements SloBucketRepository {
    private static final String IN_RANGE = " FROM slo_buckets WHERE project_id = ? AND slo_id = ? AND bucket_start >= ?"
            + " AND bucket_start < ?";

    @Override
    public void upsert(List<Slice> slices, Instant computedAt) {
        if (slices.isEmpty()) {
            return;
        }
        Db.telemetry().inTransaction(tx -> {
            PreparedBatch batch = tx.prepareBatch("""
                    INSERT INTO slo_buckets (project_id, slo_id, bucket_start, good, total, computed_at)
                    VALUES (:project, :slo, :start, :good, :total, :computed_at)
                    ON CONFLICT(project_id, slo_id, bucket_start) DO UPDATE SET
                        good = excluded.good, total = excluded.total, computed_at = excluded.computed_at""");
            for (Slice slice : slices) {
                batch.bind("project", slice.projectId()).bind("slo", slice.sloId()).bind("start", slice.events().bucket())
                        .bind("good", slice.events().good()).bind("total", slice.events().total()).bind("computed_at", computedAt).add();
            }
            return batch.execute().length;
        });
    }

    @Override
    public Events sum(UUID projectId, int sloId, Instant from, Instant to) {
        return Sql.of("SELECT COALESCE(SUM(good), 0) AS good, COALESCE(SUM(total), 0) AS total" + IN_RANGE, projectId, sloId, from,
                to).first(row -> events(row, ""));
    }

    private static Events events(Row row, String suffix) throws SQLException {
        return new Events(row.number("good" + suffix), row.number("total" + suffix));
    }

    @Override
    public Snapshot.Sums sums(UUID projectId, int sloId, Instant from, Instant to, Instant lastSixHours, Instant lastHour) {
        String since = "COALESCE(SUM(CASE WHEN bucket_start >= ? THEN %1$s ELSE 0 END), 0) AS %1$s%2$s";
        return Sql.of("SELECT COALESCE(SUM(good), 0) AS good, COALESCE(SUM(total), 0) AS total, ")
                .add(since.formatted("good", "_6h") + ", " + since.formatted("total", "_6h") + ", ", lastSixHours, lastSixHours)
                .add(since.formatted("good", "_1h") + ", " + since.formatted("total", "_1h"), lastHour, lastHour)
                .add(IN_RANGE, projectId, sloId, from, to)
                .first(row -> new Snapshot.Sums(events(row, ""), events(row, "_6h"), events(row, "_1h")));
    }

    @Override
    public List<SliBucket> series(UUID projectId, int sloId, Instant from, Instant to, int intervalMinutes) {
        return SqliteSliReads.read(Sql.of("SELECT " + SqliteSliReads.slice("bucket_start", intervalMinutes) + " AS bucket,"
                + " SUM(good) AS good, SUM(total) AS total" + IN_RANGE + " GROUP BY bucket ORDER BY bucket ASC", projectId, sloId,
                from, to), from, to);
    }

    @Override
    public void deleteBySlo(UUID projectId, int sloId) {
        Sql.of("DELETE FROM slo_buckets WHERE project_id = ? AND slo_id = ?", projectId, sloId).execute();
    }

    @Override
    public void pruneBefore(Instant cutoff) {
        Sql.of("DELETE FROM slo_buckets WHERE bucket_start < ?", cutoff).execute();
    }
}
