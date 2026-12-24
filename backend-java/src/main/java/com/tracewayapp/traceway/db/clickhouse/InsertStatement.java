package com.tracewayapp.traceway.db.clickhouse;

import com.tracewayapp.traceway.util.GoStrings;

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
        return GoStrings.parseBool(asyncInsert, byDefault) ? ASYNC_INSERT : Map.of();
    }

    public String text() {
        return "INSERT INTO " + table + " (" + String.join(", ", columns) + ")";
    }

    /** The rows in the RowBinary format; {@code values} returns a row's values in column order. */
    public <T> byte[] encode(Map<String, ColumnType> types, List<T> rows, Function<T, Object[]> values) {
        ColumnType[] ordered = columns.stream().map(column -> type(types, column)).toArray(ColumnType[]::new);
        Partition.Guard guard = partition == null ? null : partition.new Guard();
        int timeColumn = partition == null ? -1 : columns.indexOf(partition.column());
        RowBinaryOutput out = new RowBinaryOutput();
        for (T row : rows) {
            Object[] cells = values.apply(row);
            if (guard != null) {
                guard.add((Instant) cells[timeColumn]);
            }
            for (int i = 0; i < ordered.length; i++) {
                ordered[i].write(out, cells[i]);
            }
        }
        return out.toByteArray();
    }

    private ColumnType type(Map<String, ColumnType> types, String column) {
        ColumnType type = types.get(column);
        if (type == null) {
            throw new IllegalStateException("the ClickHouse table " + table + " has no column " + column);
        }
        return type;
    }
}
