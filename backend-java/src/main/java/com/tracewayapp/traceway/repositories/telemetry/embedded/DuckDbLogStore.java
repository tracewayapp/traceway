package com.tracewayapp.traceway.repositories.telemetry.embedded;

import com.tracewayapp.traceway.config.DuckDbStorage;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.query.logql.LogCount;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.springframework.stereotype.Repository;

@Repository
@DuckDbStorage
final class DuckDbLogStore extends EmbeddedLogStore {
    DuckDbLogStore(Db db) {
        super(db.telemetry());
    }

    @Override
    long nanos(ResultSet row) throws SQLException {
        return row.getLong(1);
    }

    @Override
    String time() {
        return "epoch_ns(timestamp)";
    }

    @Override
    String bucket() {
        return "CAST((epoch_ns(timestamp) - ? + ? - 1) // ? AS BIGINT)";
    }

    @Override
    String bodyBytes() {
        return "strlen(body)";
    }

    @Override
    String text(String column, String path) {
        return "json_extract_string(" + column + ", " + path + ")";
    }

    @Override
    String label(String value) {
        return "coalesce(substr(" + value + ", 1, " + (LogCount.MAX_LABEL_BYTES + 1) + "), '')";
    }
}
