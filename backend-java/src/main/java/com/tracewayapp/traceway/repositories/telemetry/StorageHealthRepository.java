package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.models.health.ClickHouseHealth;
import com.tracewayapp.traceway.models.health.DuckDbStats;
import org.jspecify.annotations.Nullable;

/** The state of the telemetry store itself, for operators. */
public interface StorageHealthRepository {
    /** {@link ClickHouseHealth#NONE} on the embedded stores. */
    ClickHouseHealth clickHouse();

    /** Null on the stores that are not DuckDB. */
    @Nullable DuckDbStats duckDb();
}
