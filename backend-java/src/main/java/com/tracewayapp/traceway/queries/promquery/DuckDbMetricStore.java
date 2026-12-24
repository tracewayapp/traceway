package com.tracewayapp.traceway.queries.promquery;

import com.tracewayapp.traceway.db.Database;
import com.tracewayapp.traceway.db.Like;
import com.tracewayapp.traceway.queries.sql.SqlRead;
import java.sql.ResultSet;
import java.sql.SQLException;

public final class DuckDbMetricStore extends EmbeddedMetricStore {
    public DuckDbMetricStore(Database database) {
        super(database);
    }

    @Override
    String time() {
        return "epoch_ms(recorded_at)";
    }

    @Override
    long millis(ResultSet row, int column) throws SQLException {
        return row.getLong(column);
    }

    @Override
    String bucket(int seconds) {
        return "CAST(epoch(time_bucket(to_seconds(" + seconds + "), recorded_at, TIMESTAMP '1970-01-01')) AS BIGINT)";
    }

    @Override
    SqlRead matches(PointRead.TagFilter filter) {
        return new SqlRead().add("j.key " + (filter.isExact() ? "= ?" : "LIKE ?" + Like.ESCAPE)
            + " AND json_extract_string(j.value, '$') = ?", filter.isExact() ? filter.key() : filter.like(), filter.value());
    }

    @Override
    String dimension() {
        return "json_extract_string(dims, '$.\"' || ? || '\"')";
    }
}
