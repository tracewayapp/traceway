package com.tracewayapp.traceway.db.clickhouse;

import java.util.Map;
import java.util.stream.Collectors;

/** The column types of a table without a server that has it. */
public final class TestTypes {
    private TestTypes() {}

    /** @param columns the name of each and its type as ClickHouse writes it */
    public static Map<String, ColumnType> of(Map<String, String> columns) {
        return columns.entrySet().stream().collect(Collectors.toMap(Map.Entry::getKey, each -> ColumnType.of(each.getValue())));
    }
}
