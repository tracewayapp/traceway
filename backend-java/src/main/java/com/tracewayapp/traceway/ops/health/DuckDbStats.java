package com.tracewayapp.traceway.ops.health;

import com.tracewayapp.traceway.db.Connections;
import com.tracewayapp.traceway.db.Database;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.InstrumentedDataSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** What the DuckDB engine holds: the {@code engine} part of {@code GET /api/health/deep} and {@code traceway.duckdb.*}. */
public record DuckDbStats(long dbSizeBytes, long walSizeBytes, long memoryUsedBytes, int readPoolInUse, long readPoolWaitCount,
        long readPoolWaitMs) {
    /** Null on the other telemetry stores. */
    public static DuckDbStats read(Db db) {
        Connections.DuckDb duckDb = db.duckDb();
        if (duckDb == null) {
            return null;
        }
        Database telemetry = db.telemetry();
        InstrumentedDataSource.PoolStats pool = ((InstrumentedDataSource) telemetry.dataSource()).stats();
        return new DuckDbStats(size(duckDb.path()), size(duckDb.path() + ".wal"), memoryUsed(telemetry), pool.inUse(),
                pool.waits(), pool.waitedNanos() / 1_000_000);
    }

    private static long memoryUsed(Database telemetry) {
        try {
            return telemetry.withHandle(handle -> handle
                    .createQuery("SELECT COALESCE(CAST(SUM(memory_usage_bytes) AS BIGINT), 0) FROM duckdb_memory()")
                    .mapTo(Long.class).one());
        } catch (RuntimeException e) {
            return 0;
        }
    }

    private static long size(String file) {
        try {
            return Files.size(Path.of(file));
        } catch (IOException e) {
            return 0;
        }
    }
}
