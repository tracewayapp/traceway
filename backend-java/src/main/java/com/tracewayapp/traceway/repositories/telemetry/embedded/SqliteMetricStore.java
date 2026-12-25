package com.tracewayapp.traceway.repositories.telemetry.embedded;

import com.tracewayapp.traceway.config.SqliteStorage;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.query.promquery.PointRead;
import com.tracewayapp.traceway.repositories.telemetry.sql.SqlRead;
import com.tracewayapp.traceway.repositories.telemetry.sql.StoredTimes;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.springframework.stereotype.Repository;

@Repository
@SqliteStorage
final class SqliteMetricStore extends EmbeddedMetricStore {
    SqliteMetricStore(Db db) {
        super(db.telemetry());
    }

    @Override
    String time() {
        return "recorded_at";
    }

    @Override
    long millis(ResultSet row, int column) throws SQLException {
        return StoredTimes.epochMillis(row.getString(column));
    }

    /**
     * strftime rounds fractions to milliseconds first, which would put 12:00:59.9999 in the 12:01 bucket, so the whole
     * seconds are cut out.
     */
    @Override
    String bucket(int seconds) {
        return "(CAST(strftime('%s', substr(recorded_at, 1, 19)) AS INTEGER) / " + seconds + ") * " + seconds;
    }

    @Override
    SqlRead matches(PointRead.TagFilter filter) {
        return new SqlRead().add("j.key " + (filter.isExact() ? "=" : "GLOB") + " ? AND j.value = ?",
            filter.isExact() ? filter.key() : filter.glob(), filter.value());
    }

    @Override
    String dimension() {
        return "json_extract(dims, '$.\"' || ? || '\"')";
    }
}
