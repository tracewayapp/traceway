package com.tracewayapp.traceway.repositories.telemetry.embedded;

import com.tracewayapp.traceway.config.SqliteStorage;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.query.logql.LogCount;
import com.tracewayapp.traceway.repositories.telemetry.sql.StoredTimes;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.springframework.stereotype.Repository;

@Repository
@SqliteStorage
final class SqliteLogStore extends EmbeddedLogStore {
    /** The stored time as nanoseconds since 1970: it is always written with nine digits after the seconds. */
    private static final String NANOS = "(CAST(strftime('%s', substr(timestamp, 1, 19)) AS INTEGER) * 1000000000"
        + " + CAST(substr(timestamp, 21, 9) AS INTEGER))";

    SqliteLogStore(Db db) {
        super(db.telemetry());
    }

    @Override
    long nanos(ResultSet row) throws SQLException {
        return StoredTimes.epochNanos(row.getString(1));
    }

    @Override
    String time() {
        return "timestamp";
    }

    @Override
    String bucket() {
        return "(" + NANOS + " - ? + ? - 1) / ?";
    }

    @Override
    String bodyBytes() {
        return "length(CAST(body AS BLOB))";
    }

    @Override
    String text(String column, String path) {
        return "json_extract(" + column + ", " + path + ")";
    }

    /** substr of a TEXT stops at an embedded NUL and one of an empty BLOB is NULL. */
    @Override
    String label(String value) {
        return "coalesce(substr(CAST(" + value + " AS BLOB), 1, " + (LogCount.MAX_LABEL_BYTES + 1) + "), '')";
    }
}
