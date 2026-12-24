package com.tracewayapp.traceway.telemetry.store;

import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.clickhouse.InsertStatement;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.io.IOException;
import java.util.List;
import java.util.function.Function;

/** Bulk writes to ClickHouse. */
@Singleton
final class ClickHouseInserts {
    private final Db db;

    @Inject
    ClickHouseInserts(Db db) {
        this.db = db;
    }

    /** Inserts every row or none. {@code values} returns a row's values in column order. */
    <T> void insert(InsertStatement insert, List<T> rows, Function<T, Object[]> values) {
        try {
            db.clickhouse().insert(insert, rows, values);
        } catch (IOException e) {
            throw new TelemetryWriteException(e);
        }
    }
}
