package com.tracewayapp.traceway.repositories.telemetry.embedded;

import com.tracewayapp.traceway.config.DuckDbStorage;
import com.tracewayapp.traceway.db.Connections;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.monitoring.StatementSpans;
import com.tracewayapp.traceway.repositories.telemetry.DroppedRows;
import com.tracewayapp.traceway.repositories.telemetry.IngestCounters;
import com.tracewayapp.traceway.repositories.telemetry.SharedWrites;
import com.tracewayapp.traceway.repositories.telemetry.TelemetryWriteException;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.duckdb.DuckDBAppender;
import org.duckdb.DuckDBConnection;
import org.springframework.stereotype.Repository;

/**
 * Bulk writes to DuckDB through its Appender, on a connection of their own that does not count against the read pool.
 *
 * <p>A row that cannot be stored is left out and counted ({@link IngestCounters}) instead of failing the others: the SDKs
 * send a failed batch again, so one bad row would come back for ever.
 */
@Repository
@DuckDbStorage
class DuckDbAppender implements RowWriter {
    private static final StatementSpans.Target TARGET = new StatementSpans.Target("duckdb", "telemetry");

    private final Db db;
    private final SharedWrites<NewRows> writes =
            new SharedWrites<>(1, SharedWrites.SHORT_PAUSE, NewRows::size,
                    failure -> !TelemetryWriteException.isTransient(failure), this::appendTogether);

    DuckDbAppender(Db db) {
        this.db = db;
    }

    /** @param rows their values in the order of {@code columns}, null in a column that takes its default */
    private record NewRows(String table, List<Connections.DuckDb.Column> columns, int[] sources, List<Object[]> rows) {
        int size() {
            return rows.size();
        }
    }

    /** The rows become visible together. */
    @Override
    public <T> List<T> write(TableRows<T> table, List<T> rows) {
        if (rows.isEmpty()) {
            return List.of();
        }
        List<Connections.DuckDb.Column> columns = db.duckDb().columns(table.table());
        List<String> names = table.columnNames();
        int[] sources = columns.stream().mapToInt(column -> names.indexOf(column.name())).toArray();
        List<T> dropped = new ArrayList<>();
        List<Object[]> cells = new ArrayList<>(rows.size());
        for (T row : rows) {
            try {
                cells.add(cells(columns, sources, table.values().apply(row)));
            } catch (RuntimeException e) {
                DroppedRows.report(table.table(), e);
                dropped.add(row);
            }
        }
        StatementSpans.Execution execution = TARGET.start("INSERT INTO " + table.table());
        try {
            writes.add(new NewRows(table.table(), columns, sources, cells));
            execution.executed(null);
            return dropped;
        } catch (TelemetryWriteException e) {
            IngestCounters.insertFailed();
            execution.executed(e.getCause());
            throw e;
        }
    }

    private void appendTogether(List<NewRows> group) {
        Map<String, List<NewRows>> tables = group.stream().collect(Collectors.groupingBy(NewRows::table));
        try (DuckDBConnection connection = db.duckDb().connect()) {
            // The Appender hands its rows over 2,048 at a time, and each time would be a transaction of its own.
            connection.setAutoCommit(false);
            for (Map.Entry<String, List<NewRows>> table : tables.entrySet()) {
                try (DuckDBAppender appender = connection.createAppender(DuckDBConnection.DEFAULT_SCHEMA, table.getKey())) {
                    for (NewRows rows : table.getValue()) {
                        for (Object[] row : rows.rows()) {
                            append(appender, rows.columns(), rows.sources(), row);
                        }
                    }
                }
            }
            connection.commit();
        } catch (SQLException e) {
            throw new TelemetryWriteException(e);
        }
    }

    /** Converts a whole row first: a row the Appender has begun cannot be taken back. */
    private static Object[] cells(List<Connections.DuckDb.Column> columns, int[] sources, Object[] values) {
        Object[] cells = new Object[columns.size()];
        for (int i = 0; i < cells.length; i++) {
            if (sources[i] >= 0) {
                cells[i] = cell(columns.get(i), values[sources[i]]);
            }
        }
        return cells;
    }

    private static Object cell(Connections.DuckDb.Column column, Object value) {
        if (value == null) {
            if (column.required()) {
                throw new IllegalArgumentException("NULL in column " + column.name());
            }
            return null;
        }
        return switch (column.type()) {
            case "VARCHAR" -> value.toString();
            case "BIGINT" -> value instanceof Boolean flag ? (flag ? 1L : 0L) : ((Number) value).longValue();
            case "UBIGINT" -> value instanceof Number number ? number.longValue() : Long.parseUnsignedLong(value.toString());
            case "DOUBLE" -> ((Number) value).doubleValue();
            case "TIMESTAMP" -> epochMicros((Instant) value);
            case "BLOB" -> (byte[]) value;
            default -> throw new IllegalStateException("column " + column.name() + " has the type " + column.type());
        };
    }

    private static long epochMicros(Instant time) {
        return Math.addExact(Math.multiplyExact(time.getEpochSecond(), 1_000_000L), time.getNano() / 1000);
    }

    private static void append(DuckDBAppender appender, List<Connections.DuckDb.Column> columns, int[] sources, Object[] cells)
            throws SQLException {
        appender.beginRow();
        for (int i = 0; i < cells.length; i++) {
            if (sources[i] < 0) {
                appender.appendDefault();
                continue;
            }
            boolean time = columns.get(i).type().equals("TIMESTAMP");
            switch (cells[i]) {
                case null -> appender.appendNull();
                case String text -> appender.append(text);
                case Double number -> appender.append(number.doubleValue());
                case byte[] bytes -> appender.append(bytes);
                case Long number when time -> appender.appendEpochMicros(number);
                case Long number -> appender.append(number.longValue());
                default -> throw new IllegalStateException("cannot append a " + cells[i].getClass());
            }
        }
        appender.endRow();
    }
}
