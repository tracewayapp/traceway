package com.tracewayapp.traceway.queries.promquery;

import com.tracewayapp.traceway.db.Database;
import com.tracewayapp.traceway.queries.sql.SqlRead;
import com.tracewayapp.traceway.queries.sql.StoredTimes;
import java.sql.ResultSet;
import java.sql.SQLException;

public final class SqliteMetricStore extends EmbeddedMetricStore {
    public SqliteMetricStore(Database database) {
        super(database);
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
