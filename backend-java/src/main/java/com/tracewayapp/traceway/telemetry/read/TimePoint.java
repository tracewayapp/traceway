package com.tracewayapp.traceway.telemetry.read;

import com.tracewayapp.traceway.db.SqlTimes;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;

/** One value of a time series ({@code models.TimeSeriesPoint}). */
public record TimePoint(Instant timestamp, double value) {
    /** The start of the bucket of {@code minutes} a row falls in, counted from the epoch. */
    static String bucket(int minutes) {
        int seconds = minutes * 60;
        return "datetime((strftime('%s', recorded_at) / " + seconds + ") * " + seconds + ", 'unixepoch')";
    }

    static Instant bucketTime(Row row) throws SQLException {
        return SqlTimes.parse(row.text("bucket"));
    }

    /** The rows of a query with the columns {@code bucket} and {@code value}. */
    static List<TimePoint> read(Sql query) {
        return query.list(row -> new TimePoint(bucketTime(row), row.decimal("value")));
    }
}
