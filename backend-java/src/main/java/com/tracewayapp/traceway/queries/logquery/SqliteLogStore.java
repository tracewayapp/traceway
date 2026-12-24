package com.tracewayapp.traceway.queries.logquery;

import com.tracewayapp.traceway.db.Database;
import com.tracewayapp.traceway.queries.sql.StoredTimes;
import java.sql.ResultSet;
import java.sql.SQLException;

public final class SqliteLogStore extends EmbeddedLogStore {
    /** The stored time as nanoseconds since 1970: it is always written with nine digits after the seconds. */
    private static final String NANOS = "(CAST(strftime('%s', substr(timestamp, 1, 19)) AS INTEGER) * 1000000000"
        + " + CAST(substr(timestamp, 21, 9) AS INTEGER))";

    public SqliteLogStore(Database database) {
        super(database);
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
