package com.tracewayapp.traceway.telemetry.store;

import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.Dialect;
import com.tracewayapp.traceway.db.SqlTimes;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.List;
import java.util.function.Function;

/**
 * Writes with SQL to an embedded telemetry database: one prepared statement, all rows in one transaction. SQLite takes its
 * rows this way; DuckDB only what replaces a row, the rest goes through {@link DuckDbAppender}.
 */
@Singleton
public final class EmbeddedInserts {
    private static final int BATCH_ROWS = 500;

    private final Db db;

    @Inject
    EmbeddedInserts(Db db) {
        this.db = db;
    }

    /** Inserts every row or none, as a {@link RowWriter}. */
    public <T> List<T> insert(TableRows<T> table, List<T> rows) {
        int width = table.columnNames().size();
        run("INSERT INTO " + table.table() + " (" + table.columns() + ") VALUES (" + "?,".repeat(width - 1) + "?)", rows,
                table.values());
        return List.of();
    }

    /** Runs a statement for every row, all of them in one transaction. */
    public <T> void run(String sql, Collection<T> rows, Function<T, Object[]> values) {
        if (rows.isEmpty()) {
            return;
        }
        db.telemetry().inTransaction(handle -> {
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

    void bind(PreparedStatement statement, Object[] values) throws SQLException {
        boolean sqlite = db.telemetry().dialect() == Dialect.SQLITE;
        for (int i = 0; i < values.length; i++) {
            int column = i + 1;
            switch (values[i]) {
                case null -> statement.setObject(column, null);
                case String text -> statement.setString(column, text);
                case Integer number -> statement.setInt(column, number);
                case Long number -> statement.setLong(column, number);
                // The SQLite that Go links stores a negative zero as zero.
                case Double number -> statement.setDouble(column, sqlite ? number + 0.0 : number);
                case Boolean flag -> statement.setInt(column, flag ? 1 : 0);
                case Instant time when sqlite -> statement.setString(column, SqlTimes.fixedNano(time));
                case Instant time -> statement.setObject(column, LocalDateTime.ofInstant(time, ZoneOffset.UTC));
                case byte[] bytes -> statement.setBytes(column, bytes);
                default -> statement.setString(column, values[i].toString());
            }
        }
    }
}
