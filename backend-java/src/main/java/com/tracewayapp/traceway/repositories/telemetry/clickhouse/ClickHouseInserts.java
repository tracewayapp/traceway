package com.tracewayapp.traceway.repositories.telemetry.clickhouse;

import com.tracewayapp.traceway.config.ClickHouseStorage;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.clickhouse.InsertStatement;
import com.tracewayapp.traceway.repositories.telemetry.TelemetryWriteException;
import java.io.IOException;
import java.util.List;
import java.util.function.Function;
import org.springframework.stereotype.Repository;

/** Bulk writes to ClickHouse. */
@Repository
@ClickHouseStorage
class ClickHouseInserts {
    private final Db db;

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
