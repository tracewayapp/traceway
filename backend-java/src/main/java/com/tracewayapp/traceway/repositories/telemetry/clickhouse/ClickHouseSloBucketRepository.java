package com.tracewayapp.traceway.repositories.telemetry.clickhouse;

import com.tracewayapp.traceway.config.ClickHouseStorage;
import com.tracewayapp.traceway.db.clickhouse.InsertStatement;
import com.tracewayapp.traceway.db.clickhouse.ResultRows;
import com.tracewayapp.traceway.models.slo.Events;
import com.tracewayapp.traceway.models.slo.Snapshot;
import com.tracewayapp.traceway.models.telemetry.SliBucket;
import com.tracewayapp.traceway.repositories.telemetry.SloBucketRepository;
import com.tracewayapp.traceway.repositories.telemetry.Sql;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Repository;

/** A slice is replaced by writing it again; the newest {@code computed_at} counts. */
@Repository
@ClickHouseStorage
public class ClickHouseSloBucketRepository implements SloBucketRepository {
    private static final InsertStatement INSERT = InsertStatement.of("slo_buckets",
            "project_id, slo_id, bucket_start, good, total, computed_at", null);
    private static final String IN_RANGE = " FROM slo_buckets FINAL WHERE project_id = ? AND slo_id = ? AND bucket_start >= ?"
            + " AND bucket_start < ?";

    private final ClickHouseSql clickHouseSql;
    private final ClickHouseSliReads clickHouseSliReads;

    ClickHouseSloBucketRepository(ClickHouseSql clickHouseSql, ClickHouseSliReads clickHouseSliReads) {
        this.clickHouseSql = clickHouseSql;
        this.clickHouseSliReads = clickHouseSliReads;
    }

    @Override
    public void upsert(List<Slice> slices, Instant computedAt) {
        clickHouseSql.insert(INSERT, slices, slice -> new Object[] {
            slice.projectId(), slice.sloId(), slice.events().bucket(), slice.events().good(), slice.events().total(), computedAt,
        });
    }

    @Override
    public Events sum(UUID projectId, int sloId, Instant from, Instant to) {
        return clickHouseSql.first(Sql.of("SELECT sum(good) AS good_events, sum(total) AS total_events" + IN_RANGE, projectId,
                sloId,
                from, to), row -> events(row, ""));
    }

    private static Events events(ResultRows row, String suffix) {
        return new Events(row.number("good_events" + suffix), row.number("total_events" + suffix));
    }

    @Override
    public Snapshot.Sums sums(UUID projectId, int sloId, Instant from, Instant to, Instant lastSixHours, Instant lastHour) {
        String since = "sumIf(good, bucket_start >= ?) AS good_events%1$s, sumIf(total, bucket_start >= ?) AS total_events%1$s";
        return clickHouseSql.first(Sql.of("SELECT sum(good) AS good_events, sum(total) AS total_events, ")
                .add(since.formatted("_6h") + ", ", lastSixHours, lastSixHours).add(since.formatted("_1h"), lastHour, lastHour)
                .add(IN_RANGE, projectId, sloId, from, to),
                row -> new Snapshot.Sums(events(row, ""), events(row, "_6h"), events(row, "_1h")));
    }

    @Override
    public List<SliBucket> series(UUID projectId, int sloId, Instant from, Instant to, int intervalMinutes) {
        return clickHouseSliReads.read(Sql.of("SELECT bucket, sum(good_events) AS good, sum(total_events) AS total FROM (SELECT "
                + ClickHouseSliReads.slice("bucket_start", intervalMinutes) + " AS bucket, good AS good_events,"
                + " total AS total_events" + IN_RANGE + ") GROUP BY bucket ORDER BY bucket ASC", projectId, sloId, from, to), from, to);
    }

    /** Empties the slices instead of deleting them, which would rewrite whole parts of the table. */
    @Override
    public void deleteBySlo(UUID projectId, int sloId) {
        clickHouseSql.execute(Sql.of("INSERT INTO slo_buckets (project_id, slo_id, bucket_start, good, total, computed_at) SELECT"
                + " project_id, slo_id, bucket_start, 0, 0, fromUnixTimestamp64Milli(?) FROM slo_buckets FINAL"
                + " WHERE project_id = ? AND slo_id = ? AND (good != 0 OR total != 0)", System.currentTimeMillis(), projectId, sloId));
    }

    /** The table has a TTL. */
    @Override
    public void pruneBefore(Instant cutoff) {}
}
