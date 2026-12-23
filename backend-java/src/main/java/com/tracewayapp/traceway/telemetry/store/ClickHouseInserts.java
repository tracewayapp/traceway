package com.tracewayapp.traceway.telemetry.store;

import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.clickhouse.InsertStatement;

import java.io.IOException;
import java.util.List;
import java.util.function.Function;

/** Bulk writes to ClickHouse. */
final class ClickHouseInserts {
    private ClickHouseInserts() {}

    /** Inserts every row or none. {@code values} returns a row's values in column order. */
    static <T> void insert(InsertStatement insert, List<T> rows, Function<T, Object[]> values) {
        try {
            Db.clickhouse().insert(insert, rows, values);
        } catch (IOException e) {
            throw new TelemetryWriteException(e);
        }
    }
}
