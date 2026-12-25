package com.tracewayapp.traceway.repositories.telemetry.embedded;

import com.tracewayapp.traceway.config.EmbeddedStorage;
import com.tracewayapp.traceway.db.Database;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.Dialect;
import com.tracewayapp.traceway.db.SqlTimes;
import com.tracewayapp.traceway.repositories.telemetry.TelemetryWriteException;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.concurrent.locks.ReentrantLock;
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
     * and an upload can lose until its busy timeout ends. Here they wait in line.
     */
    private final ReentrantLock sqliteWriter = new ReentrantLock(true);

    EmbeddedInserts(Db db) {
        this.db = db;
    }

    /** Runs a statement for every row, all of them in one transaction. */
    public <T> void run(String sql, Collection<T> rows, Function<T, Object[]> values) {
        if (rows.isEmpty()) {
            return;
        }
        write(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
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

    /** One transaction that writes. On SQLite it starts when the ones before it are done. */
    <T> T write(ConnectionCallback<T> work) {
        Database telemetry = db.telemetry();
        return inTurn(() -> telemetry.inTransaction(() -> telemetry.onConnection(work)));
    }

    /** For a statement that is a transaction by itself. */
    <T> T inTurn(Supplier<T> work) {
        if (db.telemetry().dialect() != Dialect.SQLITE) {
            return work.get();
        }
        sqliteWriter.lock();
        try {
            return work.get();
        } finally {
            sqliteWriter.unlock();
        }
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
