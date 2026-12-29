package com.tracewayapp.traceway.repositories.telemetry.embedded;

import com.tracewayapp.traceway.config.EmbeddedStorage;
import com.tracewayapp.traceway.db.Database;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.Dialect;
import com.tracewayapp.traceway.db.SqlTimes;
import com.tracewayapp.traceway.repositories.telemetry.SharedWrites;
import com.tracewayapp.traceway.repositories.telemetry.TelemetryWriteException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.stereotype.Repository;

/**
 * Writes with SQL to an embedded telemetry database: one prepared statement, all rows in one transaction. DuckDB takes only
 * what replaces a row this way, new rows go through {@link DuckDbAppender}.
 */
@Repository
@EmbeddedStorage
class EmbeddedInserts {
    private static final int BATCH_ROWS = 500;

    private final Db db;
    /**
     * SQLite has one writer at a time. Those that find it taken sleep and try again in no order, so the disk is idle in between
     * and an upload can lose until its busy timeout ends. Here they wait in line, and what waited is one transaction.
     */
    private final SharedWrites<Work<?>> sqlite =
            new SharedWrites<>(1, SharedWrites.SHORT_PAUSE, Work::rows,
                    failure -> !TelemetryWriteException.isTransient(failure), this::writeTogether);

    EmbeddedInserts(Db db) {
        this.db = db;
    }

    /** Runs a statement for every row, all of them in one transaction. */
    public <T> void run(String sql, Collection<T> rows, Function<T, Object[]> values) {
        if (rows.isEmpty()) {
            return;
        }
        // Before the turn of this write, so that others do not wait for it.
        List<Object[]> cells = rows.stream().map(values).toList();
        write(cells.size(), connection -> {
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                int pending = 0;
                for (Object[] row : cells) {
                    bind(statement, row);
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

    /**
     * Stores rows with many of them in each statement: DuckDB takes milliseconds for every statement that replaces rows.
     *
     * @param insert     up to the values
     * @param onConflict what follows them
     * @param rows       no two with the same key
     */
    public <T> void runJoined(String insert, String onConflict, Collection<T> rows, Function<T, Object[]> values) {
        if (rows.isEmpty()) {
            return;
        }
        List<Object[]> cells = rows.stream().map(values).toList();
        String row = "(" + String.join(", ", Collections.nCopies(cells.getFirst().length, "?")) + ")";
        write(cells.size(), connection -> {
            for (int start = 0; start < cells.size(); start += BATCH_ROWS) {
                List<Object[]> batch = cells.subList(start, Math.min(start + BATCH_ROWS, cells.size()));
                String sql = insert + " VALUES " + String.join(", ", Collections.nCopies(batch.size(), row)) + " " + onConflict;
                try (PreparedStatement statement = connection.prepareStatement(sql)) {
                    bind(statement, batch.stream().flatMap(Arrays::stream).toArray());
                    statement.executeUpdate();
                } catch (SQLException e) {
                    throw new TelemetryWriteException(e);
                }
            }
            return null;
        });
    }

    /** What is written in one transaction, on SQLite together with others that wait: {@code work} may run twice. */
    <T> T write(int rows, ConnectionCallback<T> work) {
        if (!isSqlite()) {
            return inTransaction(work);
        }
        Work<T> own = new Work<>(rows, work);
        sqlite.add(own);
        return own.result;
    }

    /** For a statement that is a transaction by itself. */
    <T> T inTurn(Supplier<T> work) {
        return isSqlite() ? sqlite.inTurn(work) : work.get();
    }

    private boolean isSqlite() {
        return db.telemetry().dialect() == Dialect.SQLITE;
    }

    private static final class Work<T> {
        private final int rows;
        private final ConnectionCallback<T> work;
        private T result;

        Work(int rows, ConnectionCallback<T> work) {
            this.rows = rows;
            this.work = work;
        }

        int rows() {
            return rows;
        }

        void run(Connection connection) throws SQLException {
            result = work.doInConnection(connection);
        }
    }

    private void writeTogether(List<Work<?>> group) {
        inTransaction(connection -> {
            for (Work<?> work : group) {
                work.run(connection);
            }
            return null;
        });
    }

    private <T> T inTransaction(ConnectionCallback<T> work) {
        Database telemetry = db.telemetry().writer();
        return telemetry.inTransaction(() -> telemetry.onConnection(work));
    }

    void bind(PreparedStatement statement, Object[] values) throws SQLException {
        boolean sqlite = isSqlite();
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
