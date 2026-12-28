package com.tracewayapp.traceway.repositories.telemetry.embedded;

import com.tracewayapp.traceway.config.EmbeddedStorage;
import com.tracewayapp.traceway.models.slo.Events;
import com.tracewayapp.traceway.models.slo.Snapshot;
import com.tracewayapp.traceway.models.telemetry.SliBucket;
import com.tracewayapp.traceway.repositories.telemetry.Row;
import com.tracewayapp.traceway.repositories.telemetry.SloBucketRepository;
import com.tracewayapp.traceway.repositories.telemetry.Sql;
import java.sql.SQLException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Repository;

@Repository
@EmbeddedStorage
public class EmbeddedSloBucketRepository implements SloBucketRepository {
    private static final String IN_RANGE = " FROM slo_buckets WHERE project_id = ? AND slo_id = ? AND bucket_start >= ?"
            + " AND bucket_start < ?";

    private record Key(UUID projectId, int sloId, Instant bucket) {}

    private final EmbeddedInserts embeddedInserts;
    private final EmbeddedSql embeddedSql;
    private final EmbeddedSliReads embeddedSliReads;
    private final EmbeddedDialect dialect;

    EmbeddedSloBucketRepository(EmbeddedInserts embeddedInserts, EmbeddedSql embeddedSql, EmbeddedSliReads embeddedSliReads,
            EmbeddedDialect dialect) {
        this.embeddedInserts = embeddedInserts;
        this.embeddedSql = embeddedSql;
        this.embeddedSliReads = embeddedSliReads;
        this.dialect = dialect;
    }

    @Override
    public void upsert(List<Slice> slices, Instant computedAt) {
        // A slice is there twice when a gap and the history that is still missing overlap.
        Map<Key, Slice> latest = new LinkedHashMap<>();
        slices.forEach(slice -> latest.put(new Key(slice.projectId(), slice.sloId(), slice.events().bucket()), slice));
        embeddedInserts.runJoined("INSERT INTO slo_buckets (project_id, slo_id, bucket_start, good, total, computed_at)", """
                ON CONFLICT(project_id, slo_id, bucket_start) DO UPDATE SET
                    good = excluded.good, total = excluded.total, computed_at = excluded.computed_at""", latest.values(),
                slice -> new Object[] {slice.projectId(), slice.sloId(), slice.events().bucket(), slice.events().good(),
                    slice.events().total(), computedAt});
    }

    @Override
    public Events sum(UUID projectId, int sloId, Instant from, Instant to) {
        return embeddedSql.first(Sql.of("SELECT COALESCE(SUM(good), 0) AS good, COALESCE(SUM(total), 0) AS total" + IN_RANGE,
                projectId, sloId, from,
                to), row -> events(row, ""));
    }

    private static Events events(Row row, String suffix) throws SQLException {
        return new Events(row.number("good" + suffix), row.number("total" + suffix));
    }

    @Override
    public Snapshot.Sums sums(UUID projectId, int sloId, Instant from, Instant to, Instant lastSixHours, Instant lastHour) {
        String since = "COALESCE(SUM(CASE WHEN bucket_start >= ? THEN %1$s ELSE 0 END), 0) AS %1$s%2$s";
        return embeddedSql.first(Sql.of("SELECT COALESCE(SUM(good), 0) AS good, COALESCE(SUM(total), 0) AS total, ")
                .add(since.formatted("good", "_6h") + ", " + since.formatted("total", "_6h") + ", ", lastSixHours, lastSixHours)
                .add(since.formatted("good", "_1h") + ", " + since.formatted("total", "_1h"), lastHour, lastHour)
                .add(IN_RANGE, projectId, sloId, from, to), row -> new Snapshot.Sums(events(row, ""), events(row, "_6h"),
                events(row, "_1h")));
    }

    @Override
    public List<SliBucket> series(UUID projectId, int sloId, Instant from, Instant to, int intervalMinutes) {
        return embeddedSliReads.read(Sql.of("SELECT " + dialect.bucket("bucket_start", intervalMinutes * 60L) + " AS bucket,"
                + " SUM(good) AS good, SUM(total) AS total" + IN_RANGE + " GROUP BY bucket ORDER BY bucket ASC", projectId, sloId,
                from, to), from, to);
    }

    @Override
    public void deleteBySlo(UUID projectId, int sloId) {
        embeddedSql.execute(Sql.of("DELETE FROM slo_buckets WHERE project_id = ? AND slo_id = ?", projectId, sloId));
    }

    @Override
    public void pruneBefore(Instant cutoff) {
        embeddedSql.execute(Sql.of("DELETE FROM slo_buckets WHERE bucket_start < ?", cutoff));
    }
}
