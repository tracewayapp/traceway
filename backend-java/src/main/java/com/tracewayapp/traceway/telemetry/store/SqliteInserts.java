package com.tracewayapp.traceway.telemetry.store;

import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.SqlTimes;
import com.tracewayapp.traceway.json.GoJson;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** Bulk writes to the SQLite telemetry database: one prepared statement, all rows in one transaction. */
final class SqliteInserts {
    private static final int BATCH_ROWS = 500;

    private SqliteInserts() {}

    /** Inserts every row or none. {@code values} returns a row's values in column order. */
    static <T> void insert(String table, String columns, List<T> rows, Function<T, Object[]> values) {
        int width = columns.split(",").length;
        run("INSERT INTO " + table + " (" + columns + ") VALUES (" + "?,".repeat(width - 1) + "?)", rows, values);
    }

    static <T> void run(String sql, List<T> rows, Function<T, Object[]> values) {
        if (rows.isEmpty()) {
            return;
        }
        Db.telemetry().inTransaction(handle -> {
            try (PreparedStatement statement = handle.getConnection().prepareStatement(sql)) {
                int pending = 0;
                for (T row : rows) {
                    bind(statement, values.apply(row));
                    statement.addBatch();
                    if (++pending == BATCH_ROWS) {
                        statement.executeBatch();
                        pending = 0;
                    }
                }
                if (pending > 0) {
                    statement.executeBatch();
                }
            } catch (SQLException e) {
                throw new TelemetryWriteException(e);
            }
            return null;
        });
    }

    static void bind(PreparedStatement statement, Object[] values) throws SQLException {
        for (int i = 0; i < values.length; i++) {
            int column = i + 1;
            switch (values[i]) {
                case null -> statement.setObject(column, null);
                case String text -> statement.setString(column, text);
                case Integer number -> statement.setInt(column, number);
                case Long number -> statement.setLong(column, number);
                // The SQLite that Go links stores a negative zero as zero.
                case Double number -> statement.setDouble(column, number + 0.0);
                case Boolean flag -> statement.setInt(column, flag ? 1 : 0);
                case Instant time -> statement.setString(column, SqlTimes.fixedNano(time));
                case byte[] bytes -> statement.setBytes(column, bytes);
                default -> statement.setString(column, values[i].toString());
            }
        }
    }

    /** An attribute map column: sorted JSON, {@code {}} for none. */
    static String json(Map<String, String> attributes) {
        return attributes == null || attributes.isEmpty() ? "{}" : GoJson.encodeString(attributes);
    }

    /** A list column of the AI trace table. */
    static String csv(List<String> values) {
        return values == null ? "" : String.join(",", values);
    }
}
