package com.tracewayapp.traceway.repositories.telemetry.embedded;

import java.util.Arrays;
import java.util.List;
import java.util.function.Function;

/**
 * How a value becomes a row of a table of the embedded telemetry stores.
 *
 * @param columns the columns that are written, separated by commas
 * @param values  a row's values in the order of the columns
 */
public record TableRows<T>(String table, String columns, Function<T, Object[]> values) {
    List<String> columnNames() {
        return List.of(columns.split(",\\s*"));
    }

    /** The same rows with one column more. */
    TableRows<T> with(String column, Function<T, Object> value) {
        return new TableRows<>(table, columns + ", " + column, row -> {
            Object[] before = values.apply(row);
            Object[] all = Arrays.copyOf(before, before.length + 1);
            all[before.length] = value.apply(row);
            return all;
        });
    }
}
