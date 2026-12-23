package com.tracewayapp.traceway.queries.sql;

import com.tracewayapp.traceway.db.Database;
import com.tracewayapp.traceway.db.Dialect;
import com.tracewayapp.traceway.db.SqlTimes;
import com.tracewayapp.traceway.queries.promql.engine.Interruption;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * One SELECT in the making: the text with {@code ?} placeholders and its arguments in order. It runs through plain JDBC,
 * so patterns may hold what JDBI's statement parser stumbles over, and stops when its query is interrupted.
 */
public final class SqlRead {
    /** Handles one row; returns false to stop reading. */
    @FunctionalInterface
    public interface RowReader {
        boolean read(ResultSet row) throws SQLException;
    }

    /** How often a running statement looks whether its query was interrupted. */
    private static final long POLL_MILLIS = 100;
    private static final int ROWS_BETWEEN_CHECKS = 1024;
    private static final ScheduledExecutorService WATCH = Executors.newSingleThreadScheduledExecutor(
        Thread.ofPlatform().daemon().name("query-interrupts").factory());

    private final StringBuilder sql = new StringBuilder();
    private final List<Object> arguments = new ArrayList<>();

    /** Adds text and the arguments of its placeholders. */
    public SqlRead add(String text, Object... values) {
        sql.append(text);
        arguments.addAll(List.of(values));
        return this;
    }

    /** Adds {@code ?, ?, ?}. */
    public SqlRead list(List<?> values) {
        sql.append("?, ".repeat(values.size()));
        sql.setLength(sql.length() - 2);
        arguments.addAll(values);
        return this;
    }

    public SqlRead add(SqlRead other) {
        sql.append(other.sql);
        arguments.addAll(other.arguments);
        return this;
    }

    public String text() {
        return sql.toString();
    }

    public List<Object> arguments() {
        return arguments;
    }

    /** Reads the rows one by one, throwing {@link StoreException} when the database fails. */
    public void run(Database database, Interruption interruption, RowReader reader) {
        interruption.check("storage read");
        try {
            database.withHandle(handle -> {
                try (PreparedStatement statement = handle.getConnection().prepareStatement(text())) {
                    for (int i = 0; i < arguments.size(); i++) {
                        statement.setObject(i + 1, argument(arguments.get(i), database));
                    }
                    ScheduledFuture<?> watch = watch(statement, interruption);
                    try (ResultSet rows = statement.executeQuery()) {
                        read(rows, interruption, reader);
                    } finally {
                        watch.cancel(false);
                    }
                }
                return null;
            });
        } catch (SQLException e) {
            interruption.check("storage read");
            throw new StoreException(e);
        }
    }

    private static Object argument(Object value, Database database) {
        if (!(value instanceof Instant time)) {
            return value;
        }
        return database.dialect() == Dialect.SQLITE ? SqlTimes.fixedNano(time) : LocalDateTime.ofInstant(time, ZoneOffset.UTC);
    }

    private static void read(ResultSet rows, Interruption interruption, RowReader reader) throws SQLException {
        int count = 0;
        while (rows.next()) {
            if (++count % ROWS_BETWEEN_CHECKS == 0) {
                interruption.check("storage read");
            }
            if (!reader.read(rows)) {
                return;
            }
        }
    }

    private static ScheduledFuture<?> watch(Statement statement, Interruption interruption) {
        return WATCH.scheduleAtFixedRate(() -> {
            if (interruption.isCanceled() || interruption.isExpired()) {
                try {
                    statement.cancel();
                } catch (SQLException e) {
                    // The statement ended first.
                }
            }
        }, POLL_MILLIS, POLL_MILLIS, TimeUnit.MILLISECONDS);
    }
}
