package com.tracewayapp.traceway.db.clickhouse;

import com.tracewayapp.traceway.util.Strings;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** An insert into some columns of a table. {@code partition} is null for a table without partitions. */
public record InsertStatement(String table, List<String> columns, Partition partition) {
    /**
     * With async inserts on, ClickHouse buffers concurrent inserts into the same table and writes them together, so a burst of
     * small requests makes a few parts instead of one each. Waiting keeps the contract of a synchronous insert: the answer
     * comes once the rows are written, and a failed flush fails every insert in it. The 200 ms cap matters on ClickHouse
     * Cloud, which would wait up to a second, holding a request each.
     */
    private static final Map<String, String> ASYNC_INSERT = Map.of(
            "async_insert", "1",
            "wait_for_async_insert", "1",
            "throw_on_max_partitions_per_insert_block", "0",
            "async_insert_busy_timeout_ms", "200");

    /**
     * For every insert, on servers that have them. ClickHouse builds the skip indexes of a part when it writes it, and again
     * whenever it merges it with others. That of an insert is small and soon merged, so its own indexes are left out, which
     * saves a quarter of its time. The rollups of the metrics are views, which would fill their tables one after the other.
     */
    public static final Map<String, String> SETTINGS = Map.of(
            "materialize_skip_indexes_on_insert", "0",
            "parallel_view_processing", "1");

    /** @param columns comma-separated */
    public static InsertStatement of(String table, String columns, Partition partition) {
        List<String> names = Arrays.stream(columns.split(",")).map(String::trim).toList();
        if (partition != null && !names.contains(partition.column())) {
            throw new IllegalArgumentException("chdb: partition column \"" + partition.column() + "\" is not in the insert");
        }
        return new InsertStatement(table, names, partition);
    }

    /** @param asyncInsert {@code CH_ASYNC_INSERT}, which wins over the default of the application when it is a boolean */
    public static Map<String, String> settings(String asyncInsert, boolean byDefault) {
        return Strings.parseBool(asyncInsert, byDefault) ? ASYNC_INSERT : Map.of();
    }

    public String text() {
        return "INSERT INTO " + table + " (" + String.join(", ", columns) + ")";
    }

    /**
     * The rows as one block of the Native format, which has the values of each column behind each other, as ClickHouse keeps
     * them. Rows it would first have to take apart, value by value.
     *
     * @param values returns a row's values in column order
     */
    public <T> InsertBlock encode(Map<String, ColumnType> types, List<T> rows, Function<T, Object[]> values) {
        Partition.Guard guard = partition == null ? null : partition.new Guard();
        int timeColumn = partition == null ? -1 : columns.indexOf(partition.column());
        Object[][] cells = new Object[columns.size()][rows.size()];
        for (int row = 0; row < rows.size(); row++) {
            Object[] each = values.apply(rows.get(row));
            if (guard != null) {
                guard.add((Instant) each[timeColumn]);
            }
            for (int column = 0; column < cells.length; column++) {
                cells[column][row] = each[column];
            }
        }
        NativeOutput out = new NativeOutput();
        out.length(cells.length);
        out.length(rows.size());
        int[] starts = new int[cells.length];
        int[] ends = new int[cells.length];
        for (int column = 0; column < cells.length; column++) {
            ColumnType type = type(types, columns.get(column));
            out.heading(columns.get(column), type);
            starts[column] = out.size();
            type.writePrefix(out);
            type.write(out, cells[column]);
            ends[column] = out.size();
        }
        return new InsertBlock(out.toByteArray(), rows.size(), starts, ends);
    }

    private ColumnType type(Map<String, ColumnType> types, String column) {
        ColumnType type = types.get(column);
        if (type == null) {
            throw new IllegalStateException("the ClickHouse table " + table + " has no column " + column);
        }
        return type;
    }
}
